using System;
using System.IO;
using System.Linq;
using ACadSharp.Header;
using ACadSharp.IO.DWG;
using ACadSharp.IO.DWG.DwgStreamReaders;

// Reserve above the complete physical handle map, including unmodeled objects.
// No document mutation or write permission; the add candidate must bind this source.
internal sealed class SourceHandleReservation
{
    private readonly (string Hash,long Length) fingerprint;
    internal ulong First {get;}
    internal ulong Next {get;}
    internal int Count {get;}
    private SourceHandleReservation((string Hash,long Length) fingerprint,ulong first,int count)
    {this.fingerprint=fingerprint;First=first;Count=count;Next=checked(first+(ulong)count);}

    internal static SourceHandleReservation Capture(string input,int count)
    {
        if(count<1 || count>4096)throw new InvalidDataException("Invalid handle reservation count");
        var before=SourceRecordSnapshot.Fingerprint(input);
        var sections=ContainerWriter.Sections(input,out var header,new[]{"AcDb:Header","AcDb:Handles"});
        using var handles=new MemoryStream(sections["AcDb:Handles"],false);
        var map=new DwgHandleReader(header.AcadVersion,DwgStreamReaderBase.GetStreamHandler(header.AcadVersion,handles)).Read();
        if(map.Count==0 || map.ContainsKey(0))throw new InvalidDataException("Invalid source handle map");
        var variables=new CadHeader();
        var reader=new DwgHeaderReader(header.AcadVersion,DwgStreamReaderBase.GetStreamHandler(header.AcadVersion,
            new MemoryStream(sections["AcDb:Header"],false)),variables);
        reader.Read(header.AcadMaintenanceVersion,out _);
        ulong first=ChooseFirst(variables.HandleSeed,map.Keys.Max(),count,checked((int)reader.SeedBitLength));
        if(SourceRecordSnapshot.Fingerprint(input)!=before)throw new InvalidDataException("Source changed during handle reservation");
        return new(before,first,count);
    }

    internal static ulong ChooseFirst(ulong seed,ulong maximum,int count,int seedBits)
    {
        if(count<1 || count>4096 || maximum==ulong.MaxValue || seedBits%8!=0 || seedBits<16 || seedBits>72)
            throw new InvalidDataException("Invalid handle allocation bounds");
        ulong first=Math.Max(seed,maximum+1);
        if(first==0 || first>(ulong)long.MaxValue-(ulong)count)
            throw new InvalidDataException("Handle range exceeds application identity limit");
        ulong next=first+(ulong)count;
        int bytes=seedBits/8-1;
        if(bytes<8 && next>=(1UL<<(bytes*8)))
            throw new InvalidDataException("Handle seed width expansion is not qualified");
        return first;
    }

    internal void VerifySource(string input)
    {
        if(SourceRecordSnapshot.Fingerprint(input)!=fingerprint)
            throw new InvalidDataException("Source changed after handle reservation");
    }
}
