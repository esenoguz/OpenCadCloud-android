#pragma once
#include <vector>
#include <cmath>
#include <algorithm>
#include <stdexcept>
struct SplinePoint {double x,y,w=1;};
inline std::vector<double> splineBasis(double t,int degree,const std::vector<double>& knots,int count){
 std::vector<double> b(count+degree+1,0);
 if(t==knots[count]){b[count-1]=1;return std::vector<double>(b.begin(),b.begin()+count);}
 for(int i=0;i<count+degree;i++)if(t>=knots[i]&&t<knots[i+1])b[i]=1;
 for(int d=1;d<=degree;d++)for(int i=0;i<count+degree-d;i++){double l=knots[i+d]-knots[i],r=knots[i+d+1]-knots[i+1];b[i]=(l>0?(t-knots[i])/l*b[i]:0)+(r>0?(knots[i+d+1]-t)/r*b[i+1]:0);}
 return std::vector<double>(b.begin(),b.begin()+count);
}
template<int Fixed>
inline SplinePoint splineEvaluate(double t,int span,int dynamicDegree,const std::vector<double>& knots,const std::vector<SplinePoint>& cp){
 const int degree=Fixed?Fixed:dynamicDegree;
 struct H {double x,y,w;};H d[Fixed?Fixed+1:16];
 for(int j=0;j<=degree;j++){auto p=cp[span-degree+j];d[j]={p.x*p.w,p.y*p.w,p.w};}
 for(int r=1;r<=degree;r++)for(int j=degree;j>=r;j--){int i=span-degree+j;double denominator=knots[i+degree-r+1]-knots[i];double alpha=denominator>0?(t-knots[i])/denominator:0;d[j]={(1-alpha)*d[j-1].x+alpha*d[j].x,(1-alpha)*d[j-1].y+alpha*d[j].y,(1-alpha)*d[j-1].w+alpha*d[j].w};}
 const auto p=d[degree];if(!std::isfinite(p.w)||std::abs(p.w)<1e-14)throw std::runtime_error("Invalid spline weights");return {p.x/p.w,p.y/p.w,1};
}
inline SplinePoint splineAt(double t,int degree,const std::vector<double>& knots,const std::vector<SplinePoint>& cp,int hint=-1){
 // Local de Boor evaluation: work depends on degree, not total control points.
 const int count=cp.size();if(degree<1||degree>15||count<=degree||knots.size()!=cp.size()+degree+1)throw std::runtime_error("Invalid spline structure");
 t=std::clamp(t,knots[degree],knots[count]);
 // Accept a hint only inside a nonempty half-open knot interval.
 // At a repeated knot or the final endpoint preserve upper_bound semantics.
 int span=hint>=degree && hint<count && knots[hint]<=t && t<knots[hint+1] ? hint :
          t>=knots[count]?count-1:int(std::upper_bound(knots.begin()+degree,knots.begin()+count+1,t)-knots.begin())-1;
 // Specialize the common degrees so the optimizer can keep the entire
 // de Boor triangle in registers. Preserve the rational weight calculation.
 if(degree==3)return splineEvaluate<3>(t,span,degree,knots,cp);
 if(degree==2)return splineEvaluate<2>(t,span,degree,knots,cp);
 return splineEvaluate<0>(t,span,degree,knots,cp);
}
// Chord-length global interpolation for fit-only splines without explicit tangents.
inline bool interpolateSpline(const std::vector<SplinePoint>& fit,int& degree,std::vector<double>& knots,std::vector<SplinePoint>& control){
 int n=fit.size();if(n<2||n>128)return false;degree=std::min(3,n-1);std::vector<double> u(n,0);
 for(int i=1;i<n;i++)u[i]=u[i-1]+hypot(fit[i].x-fit[i-1].x,fit[i].y-fit[i-1].y);
 if(u.back()<1e-12)return false;double length=u.back();for(auto& t:u)t/=length;
 knots.assign(n+degree+1,0);for(int i=n;i<(int)knots.size();i++)knots[i]=1;
 for(int j=1;j<n-degree;j++){double sum=0;for(int i=j;i<j+degree;i++)sum+=u[i];knots[j+degree]=sum/degree;}
 std::vector<std::vector<double>> a(n,std::vector<double>(n+2));
 for(int i=0;i<n;i++){auto b=splineBasis(u[i],degree,knots,n);for(int j=0;j<n;j++)a[i][j]=b[j];a[i][n]=fit[i].x;a[i][n+1]=fit[i].y;}
 for(int k=0;k<n;k++){int pivot=k;for(int i=k+1;i<n;i++)if(std::abs(a[i][k])>std::abs(a[pivot][k]))pivot=i;if(std::abs(a[pivot][k])<1e-12)return false;std::swap(a[k],a[pivot]);double v=a[k][k];for(int j=k;j<n+2;j++)a[k][j]/=v;for(int i=0;i<n;i++)if(i!=k){double f=a[i][k];for(int j=k;j<n+2;j++)a[i][j]-=f*a[k][j];}}
 control.clear();for(int i=0;i<n;i++)control.push_back({a[i][n],a[i][n+1],1});return true;
}
