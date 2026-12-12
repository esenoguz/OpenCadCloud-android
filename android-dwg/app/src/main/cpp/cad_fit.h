#pragma once
#include "spline_geometry.h"
// CAD fit-only curves: chord parameters, cubic C2 continuity, natural ends
// unless explicit tangent directions are supplied. O(n) tridiagonal solve.
template<class Emit>bool cadFit(const std::vector<SplinePoint>& fit,Emit emit,const SplinePoint* start=nullptr,const SplinePoint* end=nullptr){
 const size_t n=fit.size();if(n<2||n>100000)return false;
 std::vector<double> h(n-1),a(n),b(n),c(n),x(n),y(n);
 for(size_t j=0;j<n;j++)if(!std::isfinite(fit[j].x)||!std::isfinite(fit[j].y))return false;
 for(size_t j=0;j+1<n;j++){h[j]=hypot(fit[j+1].x-fit[j].x,fit[j+1].y-fit[j].y);if(h[j]<1e-12)return false;}
 b[0]=b[n-1]=1;
 for(size_t j=1;j+1<n;j++){a[j]=h[j-1];b[j]=2*(h[j-1]+h[j]);c[j]=h[j];x[j]=6*((fit[j+1].x-fit[j].x)/h[j]-(fit[j].x-fit[j-1].x)/h[j-1]);y[j]=6*((fit[j+1].y-fit[j].y)/h[j]-(fit[j].y-fit[j-1].y)/h[j-1]);}
 if(start){double length=hypot(start->x,start->y);if(length>1e-12){b[0]=2*h[0];c[0]=h[0];x[0]=6*((fit[1].x-fit[0].x)/h[0]-start->x/length);y[0]=6*((fit[1].y-fit[0].y)/h[0]-start->y/length);}}
 if(end){double length=hypot(end->x,end->y);if(length>1e-12){a[n-1]=h[n-2];b[n-1]=2*h[n-2];x[n-1]=6*(end->x/length-(fit[n-1].x-fit[n-2].x)/h[n-2]);y[n-1]=6*(end->y/length-(fit[n-1].y-fit[n-2].y)/h[n-2]);}}
 for(size_t j=1;j<n;j++){double q=a[j]/b[j-1];b[j]-=q*c[j-1];x[j]-=q*x[j-1];y[j]-=q*y[j-1];}
 x[n-1]/=b[n-1];y[n-1]/=b[n-1];for(size_t j=n-1;j-->0;){x[j]=(x[j]-c[j]*x[j+1])/b[j];y[j]=(y[j]-c[j]*y[j+1])/b[j];}
 for(size_t j=0;j+1<n;j++){auto prev=fit[j];for(int k=1;k<=32;k++){double v=k/32.,u=1-v,hh=h[j]*h[j]/6;SplinePoint next{u*fit[j].x+v*fit[j+1].x+((u*u*u-u)*x[j]+(v*v*v-v)*x[j+1])*hh,u*fit[j].y+v*fit[j+1].y+((u*u*u-u)*y[j]+(v*v*v-v)*y[j+1])*hh};emit(prev,next);prev=next;}}
 return true;
}
