using System;
using System.IO;
using System.Text;
using ACadSharp;
using ACadSharp.IO;

// Runs inside the isolated writer service. All file access goes through JobFiles;
// successful return means staged output passed the gate, not atomic publication.
internal static class ManagedAnnotationJob
{
    internal static void DeletePrimitive(string input,string output,ulong target)
    {
        var candidate=DraftCandidate.Delete(input,target,16*1024*1024);
        ContainerWriter.StageDraftDelete(input,output,candidate);
    }
    internal static void UpdatePrimitive(string input,string output,ReadOnlySpan<byte> payload,ulong target,int color)
    {
        var candidate=DraftCandidate.Update(input,payload,target,color,16*1024*1024);
        ContainerWriter.StageDraftUpdate(input,output,candidate);
    }
    internal static void AddPrimitive(string input,string output,ReadOnlySpan<byte> payload,int color)
    {
        if(string.IsNullOrEmpty(input) || string.IsNullOrEmpty(output))
            throw new InvalidDataException("Invalid drafting addition paths");
        var addition=DraftAddition.PreparePrimitive(input,payload,color,AnnotationAddition.OutputLayer,16*1024*1024);
        ContainerWriter.StagePrimitive(input,output,addition);
    }
    internal static void List(string input,string output)
        =>ListCore(input,output,false);

    internal static void ListDrawings(string input,string output)
        =>ListCore(input,output,true);

    private static void ListCore(string input,string output,bool drawings)
    {
        var before=SourceRecordSnapshot.Fingerprint(input);
        var document=ReadSource(input);
        var bytes=drawings?DraftListing.Encode(document):AnnotationListing.Encode(document);
        if(SourceRecordSnapshot.Fingerprint(input)!=before)
            throw new InvalidDataException("Source changed during listing");
        using var stream=JobFiles.Create(output);stream.Write(bytes);stream.Flush(true);
    }
    internal static void Add(string input,string output,long createdAt,double x,double y,
        double width,double height,string text,int color)
    {
        if(string.IsNullOrEmpty(input) || string.IsNullOrEmpty(output))
            throw new InvalidDataException("Invalid annotation addition paths");
        var addition=AnnotationAddition.Prepare(input,AnnotationAddition.OutputLayer,"Standard",createdAt,
            x,y,width,height,text,color,16*1024*1024);
        ContainerWriter.StageAddition(input,output,addition);
    }
    internal static void Delete(string input,string output,ulong target)
    {
        if(string.IsNullOrEmpty(input) || string.IsNullOrEmpty(output) || target==0 || target>long.MaxValue)
            throw new InvalidDataException("Invalid managed annotation delete request");
        var before=SourceRecordSnapshot.Fingerprint(input);
        var document=ReadSource(input);
        var candidate=AnnotationCandidate.Delete(input,document,target,16*1024*1024);
        if(SourceRecordSnapshot.Fingerprint(input)!=before)
            throw new InvalidDataException("Source changed during managed decode");
        ContainerWriter.StageDelete(input,output,candidate);
    }

    internal static void Update(string input,string output,ulong target,double x,double y,
        double width,double height,string text,int color)
    {
        if(string.IsNullOrEmpty(input) || string.IsNullOrEmpty(output) || target==0 || target>long.MaxValue ||
            text==null || text.IndexOf('\0')>=0 || new UTF8Encoding(false,true).GetByteCount(text)>2048 ||
            !double.IsFinite(x) || !double.IsFinite(y) || !double.IsFinite(width) || !double.IsFinite(height) ||
            width<=0 || height<=0 || !double.IsFinite(x+width) || !double.IsFinite(y+height) || !AnnotationGeometry.ValidColor(color))
            throw new InvalidDataException("Invalid managed annotation update request");
        var before=SourceRecordSnapshot.Fingerprint(input);
        var document=ReadSource(input);
        var candidate=AnnotationCandidate.Update(input,document,target,x,y,width,height,text,color,16*1024*1024);
        if(SourceRecordSnapshot.Fingerprint(input)!=before)
            throw new InvalidDataException("Source changed during managed decode");
        ContainerWriter.StageGroupedUpdate(input,output,candidate);
    }

    internal static CadDocument ReadSource(string input)
    {
        Encoding.RegisterProvider(CodePagesEncodingProvider.Instance);
        CadDocument document;
        using(var stream=JobFiles.Read(input)) {
            Span<byte> magic=stackalloc byte[6];stream.ReadExactly(magic);
            if(Encoding.ASCII.GetString(magic) is not ("AC1015" or "AC1018" or "AC1021" or "AC1024" or "AC1027" or "AC1032"))
                throw new InvalidDataException("Unsupported source DWG signature");
            stream.Position=0;
            using var reader=new DwgReader(stream);
            reader.Configuration.Failsafe=false;
            document=reader.Read();
        }
        return document;
    }
}
