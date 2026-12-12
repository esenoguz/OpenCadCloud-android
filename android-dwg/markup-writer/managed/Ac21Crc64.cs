using System;

// DWG 2007 CRC ordering and seed preparation, ODA DWG specification §5.12.
internal static class Ac21Crc64
{
    static readonly ulong[] Normal=Table(0x42f0e1eba9ea3693,false);
    static readonly ulong[] Mirrored=Table(0x95ac9329ac4bc9b5,true);
    static ulong[] Table(ulong polynomial,bool mirrored)
    {
        var table=new ulong[256];
        for(int i=0;i<256;i++) {
            ulong value=mirrored?(ulong)i:(ulong)i<<56;
            for(int j=0;j<8;j++)value=mirrored
                ? (value>>1)^((value&1)!=0?polynomial:0)
                : (value<<1)^((value>>63)!=0?polynomial:0);
            table[i]=value;
        }
        return table;
    }
    public static ulong Seed1(ulong seed,uint length)
    {
        unchecked {seed=(seed+length)*0x343fd+0x269ec3;
            return ~(seed | (seed*(0x343fdUL<<32)+(0x269ec3UL<<32)));}
    }
    public static ulong Seed2(ulong seed,uint length)
    {
        unchecked {seed=(seed+length)*0x343fd+0x269ec3;
            return ~(seed*((1UL<<32)+0x343fd)+(length+0x269ec3UL));}
    }
    public static ulong Calculate(ReadOnlySpan<byte> data,ulong seed,bool mirrored=false)
    {
        ulong crc=seed;
        while(data.Length>=8) {Chunk(data[..8],ref crc,mirrored);data=data[8..];}
        Chunk(data,ref crc,mirrored);
        return mirrored?crc:~crc;
    }
    // System-page data CRC uses the file's decoded CRC seed. The similarly
    // named PagesMapCrcSeed/SectionsMapCrcSeed metadata fields are not inputs.
    public static ulong SystemPage(ReadOnlySpan<byte> data,ulong fileSeed)
        => Calculate(data,Seed1(fileSeed,checked((uint)data.Length)),true);
    static void Chunk(ReadOnlySpan<byte> data,ref ulong crc,bool mirrored)
    {
        int n=data.Length;
        if(n==4 || n==8) {
            int half=n/2;Chunk(data[half..],ref crc,mirrored);Chunk(data[..half],ref crc,mirrored);
        } else if(n>2) {
            int split=n>4?4:2;Chunk(data[..split],ref crc,mirrored);Chunk(data[split..],ref crc,mirrored);
        } else foreach(byte value in data)crc=mirrored
            ? Mirrored[(byte)(crc^value)]^(crc>>8)
            : Normal[(byte)((crc>>56)^value)]^(crc<<8);
    }
}
