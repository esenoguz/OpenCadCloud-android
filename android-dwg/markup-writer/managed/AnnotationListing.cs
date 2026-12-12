using System;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Text.Json;
using ACadSharp;
using ACadSharp.Entities;

// Existing Android list wire contract: note retains its original MTEXT markup.
internal static class AnnotationListing
{
    internal static byte[] Encode(CadDocument document)
    {
        using var bytes=new MemoryStream();
        using var json=new Utf8JsonWriter(bytes);
        json.WriteStartArray();
        foreach(var cloud in document.BlockRecords.SelectMany(b=>b.Entities).OfType<LwPolyline>().OrderBy(e=>e.Handle)) {
            var match=AnnotationIdentity.Find(document,cloud.Handle);
            if(match==null)continue;
            double x=cloud.Vertices[0].Location.X,y=cloud.Vertices[0].Location.Y;
            double width=cloud.Vertices[8].Location.X-x,height=cloud.Vertices[16].Location.Y-y;
            if(!double.IsFinite(x)||!double.IsFinite(y)||!double.IsFinite(width)||!double.IsFinite(height))
                throw new InvalidDataException("Nonfinite annotation list geometry");
            long createdAt=0;
            if(match.IsGrouped) {
                int marker=match.Block.Name.LastIndexOf("_T",StringComparison.Ordinal);
                if(marker>=0 && long.TryParse(match.Block.Name.AsSpan(marker+2),NumberStyles.None,CultureInfo.InvariantCulture,out long value) &&
                    value>0 && value<253402300800L)createdAt=value;
            }
            json.WriteStartObject();
            json.WriteNumber("createdAt",createdAt);
            json.WriteString("handle",cloud.Handle.ToString("X",CultureInfo.InvariantCulture));
            json.WriteStartArray("rect");json.WriteNumberValue(x);json.WriteNumberValue(y);
            json.WriteNumberValue(width);json.WriteNumberValue(height);json.WriteEndArray();
            json.WriteNumber("color",cloud.Color.Index);json.WriteString("note",match.Note.Value);
            json.WriteEndObject();json.Flush();
            if(bytes.Length>16*1024*1024)throw new InvalidDataException("Annotation list exceeds memory budget");
        }
        json.WriteEndArray();json.Flush();return bytes.ToArray();
    }
}
