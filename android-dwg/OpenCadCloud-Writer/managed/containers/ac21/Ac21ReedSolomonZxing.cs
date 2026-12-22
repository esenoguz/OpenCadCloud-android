using System;
using ZXing.Common.ReedSolomon;

// DWG page framing around the unmodified Apache-2.0 ZXing.Net encoder.
// ODA Open Design Specification section 5.13 defines the two fields and stride.
internal static class Ac21ReedSolomon
{
    public static byte[] EncodeMetadata(ReadOnlySpan<byte> data,int blocks)
        => Encode(data,blocks,239,0x169);
    public static byte[] EncodeData(ReadOnlySpan<byte> data,int blocks)
        => Encode(data,blocks,251,0x11d);

    static byte[] Encode(ReadOnlySpan<byte> data,int blocks,int payloadSize,int primitive)
    {
        if(blocks<=0 || data.Length>checked(blocks*payloadSize))
            throw new ArgumentOutOfRangeException(nameof(blocks));
        var output=new byte[checked(blocks*255)];
        // Per-call encoder avoids races in ZXing's lazy generator cache.
        var encoder=new ReedSolomonEncoder(new GenericGF(primitive,256,1));
        var codeword=new int[255];
        for(int block=0;block<blocks;block++)
        {
            Array.Clear(codeword);
            for(int column=0;column<payloadSize;column++)
            {
                int at=block*payloadSize+column;
                byte value=at<data.Length?data[at]:(byte)0;
                output[column*blocks+block]=value;
                codeword[payloadSize-1-column]=value;
            }
            encoder.encode(codeword,255-payloadSize);
            for(int parity=0;parity<255-payloadSize;parity++)
                output[(payloadSize+parity)*blocks+block]=(byte)codeword[254-parity];
        }
        return output;
    }
}
