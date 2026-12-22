using System;

// DWG 2007 metadata uses interleaved RS(255,239) blocks over GF(256),
// with primitive polynomial 0x169. Coefficients/order match LibreDWG's
// reedsolomon.c (GPL-3.0-or-later); retain the bundled third-party notice.
internal static class Ac21ReedSolomon
{
    static readonly byte[] Generator = {
        0x6a,0xe3,0x63,0x1f,0xa1,0x24,0x9e,0x44,
        0x13,0x1e,0x2f,0xfc,0xfd,0xce,0xa9,0xdb
    };

    static byte Multiply(byte a, byte b, int polynomial=0x169)
    {
        int product=0, value=a;
        for(int bits=b;bits!=0;bits>>=1) {
            if((bits&1)!=0) product^=value;
            value<<=1;
            if((value&256)!=0)value^=polynomial;
        }
        return (byte)product;
    }

    public static byte[] EncodeMetadata(ReadOnlySpan<byte> data, int blocks)
        => Encode(data,blocks,239,Generator,0x169);

    static readonly byte[] DataGenerator=BuildDataGenerator();
    static byte[] BuildDataGenerator()
    {
        byte[] coefficients={1};byte root=2;
        for(int i=0;i<4;i++) {
            var next=new byte[coefficients.Length+1];
            for(int j=0;j<coefficients.Length;j++) {
                next[j]^=Multiply(coefficients[j],root,0x11d);next[j+1]^=coefficients[j];
            }
            coefficients=next;root=Multiply(root,2,0x11d);
        }
        return coefficients.AsSpan(0,4).ToArray();
    }
    public static byte[] EncodeData(ReadOnlySpan<byte> data,int blocks)
        => Encode(data,blocks,251,DataGenerator,0x11d);

    static byte[] Encode(ReadOnlySpan<byte> data,int blocks,int size,byte[] generator,int polynomial)
    {
        if(blocks<=0 || data.Length>checked(blocks*size))
            throw new ArgumentOutOfRangeException(nameof(blocks));
        var output=new byte[checked(blocks*255)];
        Span<byte> parity=stackalloc byte[generator.Length];
        for(int block=0;block<blocks;block++) {
            parity.Clear();
            for(int i=size-1;i>=0;i--) {
                byte leader=parity[^1];
                for(int j=parity.Length-1;j>0;j--)parity[j]=(byte)(parity[j-1]^Multiply(leader,generator[j],polynomial));
                int index=block*size+i;
                parity[0]=(byte)((index<data.Length?data[index]:0)^Multiply(leader,generator[0],polynomial));
            }
            for(int i=0;i<parity.Length;i++) {
                byte leader=parity[^1];
                for(int j=parity.Length-1;j>0;j--)parity[j]=(byte)(parity[j-1]^Multiply(leader,generator[j],polynomial));
                parity[0]=Multiply(leader,generator[0],polynomial);
            }
            for(int i=0;i<size;i++) {
                int index=block*size+i;
                output[i*blocks+block]=index<data.Length?data[index]:(byte)0;
            }
            for(int i=0;i<parity.Length;i++)output[(size+i)*blocks+block]=parity[i];
        }
        return output;
    }
}
