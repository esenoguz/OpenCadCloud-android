using System;
using System.IO;
using System.Text;
using System.Globalization;
using ACadSharp;
using ACadSharp.Entities;
using ACadSharp.Tables;
using CSMath;

// Creates detached geometry only. Transaction ownership, handle allocation and
// eligibility must be established separately before changing a source document.
internal static class DraftGeometry
{
    internal static Entity Create(DraftRequest request, Layer layer, TextStyle textStyle=null, DimensionStyle dimensionStyle=null, string dimensionBlockName=null)
    {
        ArgumentNullException.ThrowIfNull(request);
        ArgumentNullException.ThrowIfNull(layer);
        if(request.Operation==5)throw new InvalidDataException("Deletion has no replacement geometry");
        if(request.Kind is DraftKind.Linear or DraftKind.Aligned or DraftKind.Diameter)
            return DraftDimension.Create(request,layer,dimensionStyle,textStyle,dimensionBlockName);
        Entity entity;
        if(request.Kind==DraftKind.Line) {
            entity=new Line { StartPoint=Point(request.Points[0]),EndPoint=Point(request.Points[1]) };
        } else if(request.Kind==DraftKind.Polyline) {
            var polyline=new LwPolyline { IsClosed=request.Closed };
            foreach(var point in request.Points)polyline.Vertices.Add(new LwPolyline.Vertex(point.X,point.Y));
            entity=polyline;
        } else if(request.Kind==DraftKind.Circle) {
            var center=Point(request.Points[0]);var edge=Point(request.Points[1]);
            double radius=double.Hypot(edge.X-center.X,edge.Y-center.Y);
            if(!double.IsFinite(radius) || radius<=0)throw new InvalidDataException("Invalid circle radius");
            entity=new Circle { Center=center,Radius=radius };
        } else if(request.Kind==DraftKind.MText) {
            ArgumentNullException.ThrowIfNull(textStyle);
            var a=request.Points[0];var b=request.Points[1];
            double width=Math.Abs(b.X-a.X);
            entity=new MText {
                InsertPoint=new XYZ(Math.Min(a.X,b.X),Math.Max(a.Y,b.Y),0),
                Height=request.Height,RectangleWidth=width,HorizontalWidth=width,
                // Compatibility extent retained from observed existing writer output;
                // it is not a font-measured bounding box or the selection rectangle.
                VerticalHeight=2.5,RectangleHeight=0,
                AttachmentPoint=AttachmentPointType.TopLeft,LineSpacing=1,
                LineSpacingStyle=LineSpacingStyleType.AtLeast,Style=textStyle,
                Value=PlainMText(request.Text)
            };
        } else {
            throw new NotSupportedException("Drafting dimension layout must be qualified before creation");
        }
        entity.Layer=layer;
        entity.Color=new Color((short)request.Color);
        entity.LineWeight=LineWeightType.W25;
        return entity;
    }

    private static XYZ Point(DraftPoint point) => new(point.X,point.Y,0);

    // Escape literal controls before wrapping in the application's centered Arial
    // paragraph. ASCII Unicode escapes also survive pre-2007 DWG codepages.
    internal static string PlainMText(string text)
    {
        var result=new StringBuilder("{\\fArial|b0|i0;\\pxqc;");
        foreach(char c in text) {
            if(c=='\n')result.Append("\\P");
            else if(c is '\\' or '{' or '}')result.Append('\\').Append(c);
            else if(c>=128)result.Append("\\U+").Append(((int)c).ToString("X4",CultureInfo.InvariantCulture));
            else result.Append(c);
        }
        return result.Append('}').ToString();
    }
}
