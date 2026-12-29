#pragma once
#include "spline_geometry.h"
#include <array>

// Local chord-length cubic interpolation. The last point of a closed fit
// repeats the first. Keep that span and solve for a common seam curvature.
template<size_t D, class Point, class Emit>
bool cadFitCurve(const std::vector<Point>& fit, Emit emit, const Point* start,
                 const Point* end, bool closed) {
  using Vec = std::array<double, D>;
  auto vec = [](const Point& p) -> Vec {
    if constexpr (D == 3) return {p.x, p.y, p.z};
    else return {p.x, p.y};
  };
  auto point = [](Vec v) -> Point {
    if constexpr (D == 3) return {v[0], v[1], v[2]};
    else return {v[0], v[1]};
  };
  auto length = [](Vec v) {
    if constexpr (D == 3) return std::hypot(v[0], v[1], v[2]);
    else return std::hypot(v[0], v[1]);
  };
  const size_t n = fit.size();
  if (n < 2 || n > 100000 || (closed && (n < 4 || vec(fit.front()) != vec(fit.back()))))
    return false;
  const size_t last = n - 1;
  std::vector<double> h(last), diag(n, 1), upper(n), lower(n);
  std::vector<Vec> rhs(n);
  auto deltaAt = [&](size_t i) {
    Vec delta = vec(fit[i+1]), origin = vec(fit[i]);
    for (size_t k=0; k<D; ++k) delta[k] -= origin[k];
    return delta;
  };
  for (size_t i=0; i<last; ++i) {
    h[i] = length(deltaAt(i));
    if (!std::isfinite(h[i]) || h[i] < 1e-12) return false;
  }
  auto difference = [](Vec a, double u, Vec b, double v) {
    Vec out;
    for (size_t k=0; k<D; ++k) out[k] = 6 * (a[k]/u - b[k]/v);
    return out;
  };
  for (size_t i=1; i<last; ++i) {
    lower[i] = h[i-1];
    upper[i] = h[i];
    diag[i] = 2 * (lower[i] + upper[i]);
    rhs[i] = difference(deltaAt(i), h[i], deltaAt(i-1), h[i-1]);
  }
  Vec a = start ? vec(*start) : Vec{}, b = end ? vec(*end) : Vec{};
  if (closed) {
    if (length(a) <= 1e-12) a = b;
    if (length(b) <= 1e-12) b = a;
  }
  const bool cyclic = closed && length(a) <= 1e-12;
  // Without tangents, express each interior curvature as rhs + coeff*M0.
  // With a specified direction clamp the corresponding endpoint instead.
  std::vector<double> coeff;
  if (cyclic) {
    coeff.resize(n);
    coeff[1] = -h[0];
    coeff[last-1] = -h.back();
    lower[1] = upper[last-1] = 0;
  } else {
    if (length(a) > 1e-12) {
      diag[0] = 2*h[0];
      upper[0] = h[0];
      rhs[0] = difference(deltaAt(0), h[0], a, length(a));
    }
    if (length(b) > 1e-12) {
      diag[last] = 2*h.back();
      lower[last] = h.back();
      rhs[last] = difference(b, length(b), deltaAt(last-1), h.back());
    }
  }
  for (size_t i=1; i<n; ++i) {
    const double q = lower[i]/diag[i-1];
    diag[i] -= q*upper[i-1];
    for (size_t k=0; k<D; ++k) rhs[i][k] -= q*rhs[i-1][k];
    if (cyclic) coeff[i] -= q*coeff[i-1];
  }
  for (size_t i=n; i-- > 0;) {
    for (size_t k=0; k<D; ++k) {
      if (i<last) rhs[i][k] -= upper[i]*rhs[i+1][k];
      rhs[i][k] /= diag[i];
    }
    if (cyclic && i<last) coeff[i] = (coeff[i]-upper[i]*coeff[i+1])/diag[i];
  }
  if (cyclic) {
    Vec seam = difference(deltaAt(0), h[0], deltaAt(last-1), h.back());
    const double pivot = h[0]*(2+coeff[1]) + h.back()*(2+coeff[last-1]);
    if (!(pivot > 0)) return false;
    for (size_t k=0; k<D; ++k) {
      seam[k] = (seam[k]-h[0]*rhs[1][k]-h.back()*rhs[last-1][k])/pivot;
      for (size_t i=1; i<last; ++i) rhs[i][k] += coeff[i]*seam[k];
    }
    rhs[0] = rhs[last] = seam;
  }
  for (size_t i=0; i<last; ++i) {
    auto prev = fit[i];
    const Vec p = vec(prev), q = vec(fit[i+1]);
    const double scale = h[i]*h[i]/6;
    for (int j=1; j<=32; ++j) {
      const double v=j/32., u=1-v;
      Vec r;
      for (size_t k=0; k<D; ++k)
        r[k] = u*p[k]+v*q[k]+((u*u*u-u)*rhs[i][k]+(v*v*v-v)*rhs[i+1][k])*scale;
      auto next = point(r);
      emit(prev, next);
      prev = next;
    }
  }
  return true;
}

template<class Emit>
bool cadFit(const std::vector<SplinePoint>& fit, Emit emit,
            const SplinePoint* start=nullptr, const SplinePoint* end=nullptr) {
  return cadFitCurve<2>(fit, emit, start, end, false);
}
