using System;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Text.Json;
using ACadSharp;
using ACadSharp.Entities;

// Existing Android edit-list JSON, in reverse model order for selection priority.
internal static class DraftListing
{
    internal static byte[] Encode(CadDocument document)
    {
        using var bytes=new MemoryStream();using var json=new Utf8JsonWriter(bytes);
        var references=DraftEditPolicy.BlockReferences(document);
        json.WriteStartArray();
        foreach(var entity in document.Entities.Reverse()) {
            double height=0;
            bool primitive=DraftEditPolicy.Primitive(document,entity);
            if(!primitive && !DraftEditPolicy.LinearDimension(document,entity,out height,references))continue;
            int kind=entity switch {Line=>0,LwPolyline=>1,DimensionLinear=>3,DimensionAligned=>4,_=>throw new InvalidDataException("Unrecognized editable entity")};
            json.WriteStartObject();json.WriteString("handle",entity.Handle.ToString("X",CultureInfo.InvariantCulture));
            json.WriteNumber("kind",kind);json.WriteNumber("color",entity.Color.Index);json.WriteNumber("height",height);
            json.WriteNumber("closed",entity is LwPolyline p && p.IsClosed?1:0);json.WriteStartArray("points");
            void Point(double x,double y) {json.WriteStartArray();json.WriteNumberValue(x);json.WriteNumberValue(y);json.WriteEndArray();}
            if(entity is Line line) {Point(line.StartPoint.X,line.StartPoint.Y);Point(line.EndPoint.X,line.EndPoint.Y);}
            else if(entity is LwPolyline poly)foreach(var vertex in poly.Vertices)Point(vertex.Location.X,vertex.Location.Y);
            else if(entity is DimensionAligned dimension) {Point(dimension.FirstPoint.X,dimension.FirstPoint.Y);Point(dimension.SecondPoint.X,dimension.SecondPoint.Y);}
            json.WriteEndArray();json.WriteEndObject();json.Flush();
            if(bytes.Length>16*1024*1024)throw new InvalidDataException("Draft list exceeds memory budget");
        }
        json.WriteEndArray();json.Flush();return bytes.ToArray();
    }
}
