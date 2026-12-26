using System;
using System.Globalization;
using System.IO;
using System.Text;
using ACadSharp;
using ACadSharp.Entities;
using ACadSharp.Tables;
using CSMath;

// Port of owned independent-engine ac18_note geometry/text rules to ACadSharp.
// Detached graph only; the protected transaction owns identity and publication.
internal static class AnnotationGeometry
{
    internal static bool ValidColor(int index) => index is (>=1 and <=9) or 30 or 40 or 110 or 150 or 200 or 230;
    internal sealed record Group(BlockRecord Block, Insert Reference, LwPolyline Cloud, MText Note);

    internal static Group CreateReserved(string input,SourceHandleReservation reservation,long createdAt,
        double x,double y,double width,double height,string text,int color,Layer layer,TextStyle style)
    {
        ArgumentNullException.ThrowIfNull(reservation);
        if(reservation.Count is not (6 or 7) || layer?.Document==null || !ReferenceEquals(layer.Document,style?.Document))
            throw new InvalidDataException("Annotation reservation requires six identities and bound table references");
        reservation.VerifySource(input);
        var group=Create(reservation.First,createdAt,x,y,width,height,text,color,layer,style);
        // Keep cloud/note consecutive for the existing annotation identity contract.
        ACadSharp.CadObject[] objects={group.Block,group.Block.BlockEntity,group.Cloud,group.Note,
            group.Block.BlockEnd,group.Reference};
        for(int i=0;i<objects.Length;i++) {
            ulong handle=reservation.First+(ulong)i;
            if(layer.Document.TryGetCadObject(handle,out ACadSharp.CadObject _))
                throw new InvalidDataException("Reserved annotation identity already exists in model");
        }
        if(layer.Document.BlockRecords.Contains(group.Block.Name))
            throw new InvalidDataException("Reserved annotation block name already exists");
        for(int i=0;i<objects.Length;i++)objects[i].Handle=reservation.First+(ulong)i;
        reservation.VerifySource(input);
        return group;
    }

    internal static string BlockName(ulong reservedHandle,long createdAt)
    {
        if(reservedHandle==0 || createdAt<0 || createdAt>=253402300800L)
            throw new InvalidDataException("Invalid annotation identity");
        return "CGMARKUP_"+reservedHandle.ToString("X",CultureInfo.InvariantCulture)+
            (createdAt==0?"":"_T"+createdAt.ToString(CultureInfo.InvariantCulture));
    }

    internal static Group Create(ulong reservedBlockHandle,long createdAt,double x,double y,
        double width,double height,string text,int color,Layer layer,TextStyle style)
    {
        ArgumentNullException.ThrowIfNull(layer);ArgumentNullException.ThrowIfNull(style);
        var name=BlockName(reservedBlockHandle,createdAt);
        if(string.IsNullOrEmpty(text) || text.Contains('\0') || !AnnotationGeometry.ValidColor(color) ||
            !double.IsFinite(x) || !double.IsFinite(y) || !double.IsFinite(width) || !double.IsFinite(height) ||
            width<=0 || height<=0 || !double.IsFinite(x+width) || !double.IsFinite(y+height))
            throw new InvalidDataException("Invalid annotation box or text");
        try {if(new UTF8Encoding(false,true).GetByteCount(text)>2048)throw new InvalidDataException("Annotation text limit");}
        catch(EncoderFallbackException e) {throw new InvalidDataException("Invalid annotation Unicode",e);}
        var cloud=new LwPolyline {IsClosed=true};
        var starts=new[]{new XY(0,0),new XY(1,0),new XY(1,1),new XY(0,1)};
        var directions=new[]{new XY(1,0),new XY(0,1),new XY(-1,0),new XY(0,-1)};
        for(int edge=0;edge<4;edge++)for(int chord=0;chord<8;chord++) {
            double t=chord/8.0;
            cloud.Vertices.Add(new LwPolyline.Vertex(x+(starts[edge].X+t*directions[edge].X)*width,
                y+(starts[edge].Y+t*directions[edge].Y)*height) {Bulge=.414213562373095});
        }
        for(int i=0;i<32;i++)if(cloud.Vertices[i].Location==cloud.Vertices[(i+1)%32].Location)
            throw new InvalidDataException("Cloud chord collapsed at coordinate precision");
        var encoded=new StringBuilder("{\\fArial|b0|i0;\\W1;\\Q0;\\pxqc;");
        int lines=1,column=0,maximum=0;
        foreach(var rune in text.EnumerateRunes()) {
            bool explicitBreak = rune.Value == '\n';
            if(explicitBreak || column == 24) {
                // An empty MTEXT group after \P marks a display-only wrap.
                // Literal user braces are escaped, so this token is unambiguous.
                encoded.Append(explicitBreak ? "\\P" : "\\P{}");
                maximum = Math.Max(maximum, column);
                column = 0;
                lines++;
                if(explicitBreak)continue;
            }
            foreach(char c in rune.ToString()) {
                if(c is '\\' or '{' or '}')encoded.Append('\\');
                if(c>=128)encoded.Append("\\U+").Append(((int)c).ToString("X4",CultureInfo.InvariantCulture));
                else encoded.Append(c);
            }
            column++;
        }
        maximum=Math.Max(maximum,column);encoded.Append('}');
        double rectangle=width*.8,fontHeight=(height*.8)/(lines*1.8);
        if(maximum>0)fontHeight=Math.Min(fontHeight,rectangle/(maximum*1.2));
        double extentWidth=maximum*fontHeight*1.2,extentHeight=lines*fontHeight*1.8;
        if(!double.IsFinite(fontHeight) || fontHeight<=0 || !double.IsFinite(extentWidth) || !double.IsFinite(extentHeight) || rectangle<=0)
            throw new InvalidDataException("Unrepresentable annotation layout");
        var note=new MText {Value=encoded.ToString(),Style=style,InsertPoint=new XYZ(x+width*.5,y+height*.5,0),
            Height=fontHeight,RectangleWidth=rectangle,HorizontalWidth=extentWidth,VerticalHeight=extentHeight,
            AttachmentPoint=AttachmentPointType.MiddleCenter,LineSpacing=1,LineSpacingStyle=LineSpacingStyleType.AtLeast};
        foreach(Entity entity in new Entity[]{cloud,note}) {
            entity.Layer=layer;entity.Color=new Color((short)color);entity.LineWeight=LineWeightType.W100;
        }
        var block=new BlockRecord(name);
        block.Entities.Add(cloud);block.Entities.Add(note);
        var reference=new Insert(block) {Layer=layer,Color=new Color((short)color)};
        return new(block,reference,cloud,note);
    }
}
