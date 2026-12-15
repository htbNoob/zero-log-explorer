// Minimal photon Monte Carlo for the Radiacode Zero study.
// Physics: photoelectric absorption and Compton scattering (Klein-Nishina angles), energies 20 keV-3 MeV.
// Electrons deposit their energy where they are made; Rayleigh scattering and pair production are ignored.
// Modes:
//   det  E_keV N geom(0=front beam,1=isotropic)      -> counts above thresholds in a 14 mm polystyrene cube in a 1.5 mm polycarbonate case
//   half lines N mat dens srcmode(0=uniform depth zmax, 1=exponential relaxation) par heights...  -> fluence spectra above ground
//   slab lines N dens thick distances...              -> fluence spectra beside an infinite concrete wall
//   room lines N dens thick src(0=walls,1=room air)   -> fluence spectra at room centre and 6 cm from a wall
#include <stdio.h>
#include <stdlib.h>
#include <stdint.h>
#include <math.h>
#include <string.h>

static uint64_t S[4];
static inline uint64_t rotl(uint64_t x,int k){return (x<<k)|(x>>(64-k));}
static inline uint64_t nxt(void){uint64_t r=S[0]+S[3],t=S[1]<<17;S[2]^=S[0];S[3]^=S[1];S[1]^=S[2];S[0]^=S[3];S[2]^=t;S[3]=rotl(S[3],45);return r;}
static inline double rnd(void){return ((nxt()>>11)+0.5)*0x1.0p-53;}
static void seed(uint64_t s){for(int i=0;i<4;i++){s+=0x9E3779B97F4A7C15ULL;uint64_t z=s;z=(z^(z>>30))*0xBF58476D1CE4E5B9ULL;z=(z^(z>>27))*0x94D049BB133111EBULL;S[i]=z^(z>>31);}}

#define NEX 400
#define MAXM 8
typedef struct{char name[32];double rho;double lE[NEX],pe[NEX],co[NEX];}Mat;
static Mat M[MAXM];static int NM,NE;
static int matid(const char*n){for(int i=0;i<NM;i++)if(!strcmp(M[i].name,n))return i;fprintf(stderr,"no material %s\n",n);exit(1);}
static void load(void){FILE*f=fopen("xs.txt","r");if(!f){perror("xs.txt");exit(1);}if(fscanf(f,"%d %d",&NM,&NE)!=2)exit(1);
  for(int m=0;m<NM;m++){if(fscanf(f,"%31s %lf",M[m].name,&M[m].rho)!=2)exit(1);for(int i=0;i<NE;i++){double E;if(fscanf(f,"%lf %lf %lf",&E,&M[m].pe[i],&M[m].co[i])!=3)exit(1);M[m].lE[i]=log(E);}}fclose(f);}
// linear coefficients (1/cm) at density d
static inline void mu(int m,double d,double E,double*mpe,double*mco){
  if(m<0){*mpe=*mco=0;return;}Mat*a=&M[m];double l=log(E);
  double fi=(l-a->lE[0])/(a->lE[NE-1]-a->lE[0])*(NE-1);int i=(int)fi;if(i<0)i=0;if(i>NE-2)i=NE-2;double t=fi-i;
  *mpe=d*exp(log(a->pe[i])*(1-t)+log(a->pe[i+1])*t);*mco=d*exp(log(a->co[i])*(1-t)+log(a->co[i+1])*t);}

// Klein-Nishina sampling (Geant4 G4KleinNishinaCompton scheme); returns new energy, sets cos theta
static double compton(double E,double*cth){double k=E/510.99895,e0=1/(1+2*k),e02=e0*e0,a1=-log(e0),a2=a1+0.5*(1-e02),eps,eps2,onec,sint2,g;
  do{if(a1/a2>rnd()){eps=exp(-a1*rnd());eps2=eps*eps;}else{eps2=e02+(1-e02)*rnd();eps=sqrt(eps2);}
     onec=(1-eps)/(eps*k);sint2=onec*(2-onec);g=1-eps*sint2/(1+eps2);}while(g<rnd());
  *cth=1-onec;return eps*E;}
static void rotate(double*u,double c){double s=sqrt(fmax(0,1-c*c)),ph=2*M_PI*rnd(),cp=cos(ph),sp=sin(ph),ux=u[0],uy=u[1],uz=u[2];
  if(fabs(uz)>0.99999){u[0]=s*cp;u[1]=s*sp;u[2]=c*(uz>0?1:-1);}
  else{double t=sqrt(1-uz*uz);u[0]=s*(ux*uz*cp-uy*sp)/t+ux*c;u[1]=s*(uy*uz*cp+ux*sp)/t+uy*c;u[2]=-s*cp*t+uz*c;}
  double n=sqrt(u[0]*u[0]+u[1]*u[1]+u[2]*u[2]);u[0]/=n;u[1]/=n;u[2]/=n;}
static void isodir(double*u){double z=2*rnd()-1,p=2*M_PI*rnd(),s=sqrt(1-z*z);u[0]=s*cos(p);u[1]=s*sin(p);u[2]=z;}

// ---------- boxes ----------
typedef struct{double lo[3],hi[3];}Box;
static inline int inbox(const Box*b,const double*p){for(int i=0;i<3;i++)if(p[i]<=b->lo[i]||p[i]>=b->hi[i])return 0;return 1;}
static inline double exitbox(const Box*b,const double*p,const double*u){double t=1e30;for(int i=0;i<3;i++){if(u[i]>0)t=fmin(t,(b->hi[i]-p[i])/u[i]);else if(u[i]<0)t=fmin(t,(b->lo[i]-p[i])/u[i]);}return t;}
static inline double enterbox(const Box*b,const double*p,const double*u){double t0=-1e30,t1=1e30;for(int i=0;i<3;i++){
  if(fabs(u[i])<1e-15){if(p[i]<=b->lo[i]||p[i]>=b->hi[i])return 1e30;continue;}
  double a=(b->lo[i]-p[i])/u[i],c=(b->hi[i]-p[i])/u[i];if(a>c){double z=a;a=c;c=z;}if(a>t0)t0=a;if(c<t1)t1=c;}
  return (t1>=t0&&t0>0)?t0:1e30;}

#define ECUT 20.0
#define NB 1600
#define BW 2.0   /* keV per spectrum bin */
static inline int bin(double E){int b=(int)(E/BW);return b<0?0:(b>=NB?NB-1:b);}

// ---------- lines ----------
static double LE[64],LC[64];static int NL;static double LSUM;
static void loadlines(const char*fn){FILE*f=fopen(fn,"r");if(!f){perror(fn);exit(1);}NL=0;LSUM=0;double e,y;while(NL<64&&fscanf(f,"%lf %lf",&e,&y)==2){LE[NL]=e;LSUM+=y;LC[NL]=LSUM;NL++;}fclose(f);}
static double pickline(void){double r=rnd()*LSUM;for(int i=0;i<NL;i++)if(r<=LC[i])return LE[i];return LE[NL-1];}

// =============== detector ===============
static int run_det(double E0,long N,int geom){
  int poly=matid("polystyrene"),pc=matid("polycarbonate");
  double a=0.7,b=0.85; Box cube={{-a,-a,-a},{a,a,a}},shell={{-b,-b,-b},{b,b,b}};
  const int NT=41; long cnt[41]={0}; double depsum=0; // thresholds 0..200 keV in 5 keV steps
  double area; double Rs=1.6;
  if(geom==0)area=(2*b+0.1)*(2*b+0.1); else area=M_PI*Rs*Rs;
  for(long n=0;n<N;n++){
    double p[3],u[3],E=E0,dep=0;
    if(geom==0){p[0]=-b-0.01;p[1]=(rnd()-0.5)*(2*b+0.1);p[2]=(rnd()-0.5)*(2*b+0.1);u[0]=1;u[1]=u[2]=0;}
    else{double q[3];isodir(q);for(int i=0;i<3;i++)p[i]=Rs*q[i];double n0[3]={-q[0],-q[1],-q[2]};
      double c=sqrt(rnd());u[0]=n0[0];u[1]=n0[1];u[2]=n0[2];rotate(u,c);}
    for(int it=0;it<10000;it++){
      int reg=inbox(&cube,p)?2:(inbox(&shell,p)?1:0);
      double d;
      if(reg==2)d=exitbox(&cube,p,u);
      else if(reg==1)d=fmin(enterbox(&cube,p,u),exitbox(&shell,p,u));
      else{d=enterbox(&shell,p,u);if(d>=1e29)break;for(int i=0;i<3;i++)p[i]+=u[i]*(d+1e-9);continue;}
      double mpe,mco;mu(reg==2?poly:pc,M[reg==2?poly:pc].rho,E,&mpe,&mco);
      double s=-log(rnd())/(mpe+mco);
      if(s>=d){for(int i=0;i<3;i++)p[i]+=u[i]*(d+1e-9);continue;}
      for(int i=0;i<3;i++)p[i]+=u[i]*s;
      if(rnd()*(mpe+mco)<mpe){if(reg==2)dep+=E;break;}
      double c;double E2=compton(E,&c);if(reg==2)dep+=E-E2;E=E2;rotate(u,c);
      if(E<ECUT){if(reg==2)dep+=E;break;}
    }
    if(dep>0){for(int t=0;t<NT;t++)if(dep>5.0*t)cnt[t]++;depsum+=dep;}
  }
  printf("%g",E0);for(int t=0;t<NT;t++)printf(" %.6g",(double)cnt[t]/N*area);printf(" %.6g\n",cnt[0]?depsum/cnt[0]:0);
  return 0;}

// =============== layered (z only) ===============
// layers: half-space: soil z<0, air 0<z<zair ; slab: concrete 0<z<t, vacuum elsewhere
static int NLAY;static double ZLO[4],ZHI[4],DEN[4];static int MID[4];
static int layer(double z){for(int i=0;i<NLAY;i++)if(z>ZLO[i]&&z<ZHI[i])return i;return -1;}
static double nextedge(double z,double uz){double best=1e30;for(int i=0;i<NLAY;i++){double e[2]={ZLO[i],ZHI[i]};for(int j=0;j<2;j++){double d=(e[j]-z)/uz;if(d>1e-12&&d<best)best=d;}}return best;}
static double SPEC[8][NB],UNC[8][NB];static double ZP[8];static int NP;
static void scoreplanes(double z0,double z1,double uz,double E,int unc){for(int k=0;k<NP;k++){if((z0<ZP[k]&&z1>=ZP[k])||(z0>ZP[k]&&z1<=ZP[k])){double w=1/fabs(uz);SPEC[k][bin(E)]+=w;if(unc)UNC[k][bin(E)]+=w;}}}
static void transport_z(double z,double uz,double E){
  int scat=0;
  for(int it=0;it<100000;it++){
    int L=layer(z);double d=nextedge(z,uz);
    if(L<0){ // vacuum: fly to the next layer edge or away
      double z1=(d>=1e29)?(uz>0?1e12:-1e12):z+uz*(d+1e-9);scoreplanes(z,z1,uz,E,!scat);if(d>=1e29)return;z=z1;continue;}
    double mpe,mco;mu(MID[L],DEN[L],E,&mpe,&mco);double s=-log(rnd())/(mpe+mco);
    if(s>=d){double z1=z+uz*(d+1e-9);scoreplanes(z,z1,uz,E,!scat);z=z1;continue;}
    double z1=z+uz*s;scoreplanes(z,z1,uz,E,!scat);z=z1;
    if(rnd()*(mpe+mco)<mpe)return;
    double c;E=compton(E,&c);scat=1;double u[3]={sqrt(fmax(0,1-uz*uz)),0,uz};rotate(u,c);uz=u[2];
    if(E<ECUT)return;
    if(fabs(uz)<1e-9)uz=1e-9;
  }}
static void dump(long N,int n,const char*tag){for(int k=0;k<n;k++){printf("# %s %g\n",tag,ZP[k]);for(int b=0;b<NB;b++)if(SPEC[k][b]>0)printf("%g %.6e %.6e\n",(b+0.5)*BW,SPEC[k][b]/N,UNC[k][b]/N);}}

// =============== room ===============
typedef struct{double c[3],r;}Sph;
static double RSPEC[4][NB],RUNC[4][NB];static Sph SP[4];static int NSP;
static void chords(const double*p,const double*u,double s,double E,int unc){for(int k=0;k<NSP;k++){double q[3]={p[0]-SP[k].c[0],p[1]-SP[k].c[1],p[2]-SP[k].c[2]};
  double bq=q[0]*u[0]+q[1]*u[1]+q[2]*u[2],cq=q[0]*q[0]+q[1]*q[1]+q[2]*q[2]-SP[k].r*SP[k].r,disc=bq*bq-cq;if(disc<=0)continue;double sq=sqrt(disc),t0=-bq-sq,t1=-bq+sq;
  if(t0<0)t0=0;if(t1>s)t1=s;if(t1>t0){RSPEC[k][bin(E)]+=t1-t0;if(unc)RUNC[k][bin(E)]+=t1-t0;}}}

int main(int argc,char**argv){
  if(argc<2){fprintf(stderr,"usage: see header\n");return 1;}
  load();seed(12345+argc);
  if(!strcmp(argv[1],"det")){return run_det(atof(argv[2]),atol(argv[3]),atoi(argv[4]));}
  if(!strcmp(argv[1],"half")){ // half lines N mat dens srcmode par h1 h2...
    loadlines(argv[2]);long N=atol(argv[3]);int m=matid(argv[4]);double dens=atof(argv[5]);int sm=atoi(argv[6]);double par=atof(argv[7]);
    NLAY=2;ZLO[0]=-1e9;ZHI[0]=0;MID[0]=m;DEN[0]=dens;ZLO[1]=0;ZHI[1]=3e4;MID[1]=matid("air");DEN[1]=M[MID[1]].rho;
    NP=argc-8;for(int k=0;k<NP;k++)ZP[k]=atof(argv[8+k]);
    for(long n=0;n<N;n++){double z=sm==0?-par*rnd():-(par/dens)*(-log(rnd()));double uz=2*rnd()-1;transport_z(z,uz,pickline());}
    dump(N,NP,"height");return 0;}
  if(!strcmp(argv[1],"slab")){ // slab lines N dens thick d1 d2...
    loadlines(argv[2]);long N=atol(argv[3]);double dens=atof(argv[4]),t=atof(argv[5]);
    NLAY=1;ZLO[0]=0;ZHI[0]=t;MID[0]=matid("concrete");DEN[0]=dens;
    NP=argc-6;for(int k=0;k<NP;k++)ZP[k]=t+atof(argv[6+k]);
    for(long n=0;n<N;n++){double z=t*rnd(),uz=2*rnd()-1;transport_z(z,uz,pickline());}
    for(int k=0;k<NP;k++)ZP[k]-=t;dump(N,NP,"distance");return 0;}
  if(!strcmp(argv[1],"room")){ // room lines N dens thick src
    loadlines(argv[2]);long N=atol(argv[3]);double dens=atof(argv[4]),t=atof(argv[5]);int src=atoi(argv[6]);
    double L=400,W=500,H=280;Box in={{0,0,0},{L,W,H}},out={{-t,-t,-t},{L+t,W+t,H+t}};int conc=matid("concrete");
    NSP=2;SP[0]=(Sph){{L/2,W/2,100},25};SP[1]=(Sph){{6,W/2,100},4};
    for(long n=0;n<N;n++){double p[3],u[3];
      if(src==0){do{for(int i=0;i<3;i++)p[i]=out.lo[i]+(out.hi[i]-out.lo[i])*rnd();}while(inbox(&in,p));}
      else{for(int i=0;i<3;i++)p[i]=in.lo[i]+(in.hi[i]-in.lo[i])*rnd();}
      isodir(u);double E=pickline();int scat=0;
      for(int it=0;it<100000;it++){
        if(inbox(&in,p)){double d=exitbox(&in,p,u);chords(p,u,d,E,!scat);for(int i=0;i<3;i++)p[i]+=u[i]*(d+1e-7);continue;}
        if(!inbox(&out,p))break;
        double d=fmin(enterbox(&in,p,u),exitbox(&out,p,u));double mpe,mco;mu(conc,dens,E,&mpe,&mco);double s=-log(rnd())/(mpe+mco);
        if(s>=d){for(int i=0;i<3;i++)p[i]+=u[i]*(d+1e-7);continue;}
        for(int i=0;i<3;i++)p[i]+=u[i]*s;if(rnd()*(mpe+mco)<mpe)break;double c;E=compton(E,&c);scat=1;rotate(u,c);if(E<ECUT)break;}
    }
    for(int k=0;k<NSP;k++){printf("# sphere %d %g %g %g %g\n",k,SP[k].c[0],SP[k].c[1],SP[k].c[2],SP[k].r);for(int b=0;b<NB;b++)if(RSPEC[k][b]>0)printf("%g %.6e %.6e\n",(b+0.5)*BW,RSPEC[k][b]/N,RUNC[k][b]/N);}
    return 0;}
  fprintf(stderr,"unknown mode\n");return 1;}
