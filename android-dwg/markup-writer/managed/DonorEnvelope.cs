using System;
using System.IO;
using System.Text;
using System.Collections.Generic;
using ACadSharp;
using ACadSharp.IO.DWG;

// Private sparse-object transport. Never a DWG, source document, or commit candidate.
internal static class DonorEnvelope
{
    const int Limit=256*1024*1024;
    public static bool IsEnvelope(Stream input)
    {
        long position=input.Position;
        Span<byte> magic=stackalloc byte[8];
        try { return input.ReadAtLeast(magic,8,false)==8 && magic.SequenceEqual("CGDONR01"u8); }
        finally { input.Position=position; }
    }
    static ACadVersion Version(string value) => value switch {
        "AC1015"=>ACadVersion.AC1015,"AC1018"=>ACadVersion.AC1018,
        "AC1021"=>ACadVersion.AC1021,"AC1024"=>ACadVersion.AC1024,
        "AC1027"=>ACadVersion.AC1027,"AC1032"=>ACadVersion.AC1032,
        _=>throw new InvalidDataException("Unsupported donor version")
    };
    public static void Write(Stream output,ACadVersion version,byte[] objects,byte[] handles)
    {
        Version(version.ToString());
        if(objects.Length==0 || handles.Length==0 || (long)objects.Length+handles.Length>Limit)
            throw new InvalidDataException("Invalid donor section sizes");
        using var writer=new BinaryWriter(output,Encoding.ASCII,true);
        writer.Write("CGDONR01"u8);writer.Write(Encoding.ASCII.GetBytes(version.ToString()));
        writer.Write((ushort)0);writer.Write((ulong)objects.Length);writer.Write((ulong)handles.Length);
        writer.Write(objects);writer.Write(handles);
    }
    public static Dictionary<string,byte[]> Read(Stream input,out DwgFileHeaderAC18 header)
    {
        if(!IsEnvelope(input))throw new InvalidDataException("Invalid donor envelope signature");
        using var reader=new BinaryReader(input,Encoding.ASCII,true);
        reader.ReadBytes(8);
        var version=Version(Encoding.ASCII.GetString(reader.ReadBytes(6)));
        if(reader.ReadUInt16()!=0)throw new InvalidDataException("Invalid donor reserved bits");
        ulong objects=reader.ReadUInt64(),handles=reader.ReadUInt64();
        if(objects==0 || handles==0 || objects>Limit || handles>Limit || objects+handles>Limit ||
            objects+handles!=(ulong)(input.Length-input.Position))
            throw new InvalidDataException("Invalid donor payload length");
        var objectBytes=new byte[(int)objects];input.ReadExactly(objectBytes);
        var handleBytes=new byte[(int)handles];input.ReadExactly(handleBytes);
        header=version==ACadVersion.AC1021?new DwgFileHeaderAC21(version):new DwgFileHeaderAC18(version);
        return new() {{"AcDb:AcDbObjects",objectBytes},{"AcDb:Handles",handleBytes}};
    }
}
