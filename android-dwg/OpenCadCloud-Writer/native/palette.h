#pragma once
static inline int valid_palette_color(int index) {
  return (index >= 1 && index <= 9) || index == 30 || index == 40 ||
         index == 110 || index == 150 || index == 200 || index == 230;
}
