#pragma once
#include <cstddef>

// Capacity exhaustion is an expected outcome when exploring a block.
// Refuse the first item that would exceed the budget, then reject every
// subsequent item until the caller discards this entire speculative mesh.
class BlockCapture {
 std::size_t remaining=0;
 bool rejected=false;
 public:
 void reset(std::size_t bytes){remaining=bytes;rejected=false;}
 bool full()const{return rejected;}
 void reject(){rejected=true;}
 template<class Item> bool accept(){
  if(rejected || remaining<sizeof(Item)){rejected=true;return false;}
  remaining-=sizeof(Item);
  return true;
 }
};
