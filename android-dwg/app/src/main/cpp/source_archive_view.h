#pragma once
#include "source_archive.h"
#include "lazy_records.h"
#include <vector>
bool cg_archive_read(Bit_Chain&,std::vector<unsigned char>&);
bool cg_archive_descriptor(const Bit_Chain&,size_t,std::vector<uint64_t>&);
