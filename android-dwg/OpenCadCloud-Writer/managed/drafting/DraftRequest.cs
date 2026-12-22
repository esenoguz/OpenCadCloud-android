using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Text;

// Application wire contract from DraftCommand.payload, not a codec-specific format.
// Parsing a request never authorizes editing an existing object.
internal sealed record DraftRequest(int Operation, ulong Target, DraftKind Kind,
    bool Closed, double Height, IReadOnlyList<DraftPoint> Points, string Text, int Color)
{
    private static readonly UTF8Encoding Utf8 = new(false, true);

    internal static DraftRequest Parse(ReadOnlySpan<byte> payload, int operation, ulong target, int color)
    {
        if(operation is <3 or >5 || (operation==3 ? target!=0 : target==0 || target>long.MaxValue) ||
            !AnnotationGeometry.ValidColor(color) || payload.Length is 0 or >32768 || payload.IndexOf((byte)0)>=0)
            throw new InvalidDataException("Invalid drafting request");
        string value;
        try { value=Utf8.GetString(payload); }
        catch(DecoderFallbackException e) { throw new InvalidDataException("Invalid drafting UTF-8",e); }
        int separator=value.IndexOf('\n');
        if(separator<0)throw new InvalidDataException("Missing drafting text separator");
        var fields=value[..separator].Split(' ',StringSplitOptions.RemoveEmptyEntries);
        if(fields.Length<4 || !Integer(fields[0],out int kind) || kind is <0 or >6 ||
            !Integer(fields[1],out int closed) || closed is <0 or >1 ||
            !Number(fields[2],out double height) || height<=0 ||
            !Integer(fields[3],out int count) || count is <2 or >256 || fields.Length!=4+count*2)
            throw new InvalidDataException("Invalid drafting header");
        var tool=(DraftKind)kind;
        int required=tool is DraftKind.Linear or DraftKind.Aligned ? 3 : 2;
        if(tool==DraftKind.Polyline ? count<(closed==1?3:2) : count!=required)
            throw new InvalidDataException("Invalid drafting point count");
        var points=new DraftPoint[count];
        for(int i=0;i<count;i++) {
            if(!Number(fields[4+i*2],out double x) || !Number(fields[5+i*2],out double y))
                throw new InvalidDataException("Invalid drafting coordinate");
            points[i]=new(x,y);
        }
        // The last dimension point is a placement point, not another measured endpoint.
        int geometryCount=tool is DraftKind.Linear or DraftKind.Aligned ? 2 : count;
        for(int i=1;i<geometryCount;i++) {
            double dx=points[i].X-points[i-1].X,dy=points[i].Y-points[i-1].Y;
            if(!double.IsFinite(dx) || !double.IsFinite(dy) || (dx==0 && dy==0))
                throw new InvalidDataException("Degenerate drafting geometry");
        }
        string text=value[(separator+1)..];
        if(tool==DraftKind.MText && (string.IsNullOrWhiteSpace(text) || Utf8.GetByteCount(text)>2048 ||
            points[1].X==points[0].X || points[1].Y==points[0].Y))
            throw new InvalidDataException("Invalid drafting text rectangle");
        return new(operation,target,tool,closed==1,height,Array.AsReadOnly(points),text,color);
    }

    private static bool Integer(string value,out int result) =>
        int.TryParse(value,NumberStyles.None,CultureInfo.InvariantCulture,out result);
    private static bool Number(string value,out double result) =>
        double.TryParse(value,NumberStyles.Float,CultureInfo.InvariantCulture,out result) && double.IsFinite(result);
}

internal enum DraftKind { Line, Polyline, Circle, Linear, Aligned, Diameter, MText }
internal readonly record struct DraftPoint(double X,double Y);
