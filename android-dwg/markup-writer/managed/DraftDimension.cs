using System;
using System.Globalization;
using System.IO;
using ACadSharp;
using ACadSharp.Entities;
using ACadSharp.Tables;
using ACadSharp.Types;
using CSMath;
using ACadSharp.XData;

// Application dimension picture: line, two diagonal ticks, centered measurement.
// Returns a detached graph. The transaction assigns unique handles and publishes it.
internal static class DraftDimension
{
    internal static Dimension Create(DraftRequest request, Layer layer,
        DimensionStyle style, TextStyle textStyle, string blockName)
    {
        ArgumentNullException.ThrowIfNull(request);
        ArgumentNullException.ThrowIfNull(layer);
        ArgumentNullException.ThrowIfNull(style);
        ArgumentNullException.ThrowIfNull(textStyle);
        bool diameter=request.Kind==DraftKind.Diameter;
        if(request.Operation==5 || request.Kind is not (DraftKind.Linear or DraftKind.Aligned or DraftKind.Diameter) ||
            request.Points.Count!=(diameter?2:3) || string.IsNullOrEmpty(blockName) || !blockName.StartsWith("*D",StringComparison.Ordinal))
            throw new InvalidDataException("Invalid drafting dimension request");
        var a=P(request.Points[0]);var b=P(request.Points[1]);var location=diameter?a/2+b/2:P(request.Points[2]);
        double dx=b.X-a.X,dy=b.Y-a.Y,length=double.Hypot(dx,dy);
        if(!double.IsFinite(length) || length<=0)throw new InvalidDataException("Invalid dimension length");
        XYZ first,second;
        Dimension dimension;
        if(diameter) {
            first=a;second=b;
            dimension=new DimensionDiameter {DefinitionPoint=a,AngleVertex=b,LeaderLength=0};
        } else if(request.Kind==DraftKind.Linear) {
            bool horizontal=Math.Abs(dx)>=Math.Abs(dy);
            first=horizontal?new XYZ(a.X,location.Y,0):new XYZ(location.X,a.Y,0);
            second=horizontal?new XYZ(b.X,location.Y,0):new XYZ(location.X,b.Y,0);
            dimension=new DimensionLinear { Rotation=horizontal?0:Math.PI/2 };
        } else {
            double nx=-dy/length,ny=dx/length;
            double offset=(location.X-a.X)*nx+(location.Y-a.Y)*ny;
            first=new XYZ(a.X+nx*offset,a.Y+ny*offset,0);
            second=new XYZ(b.X+nx*offset,b.Y+ny*offset,0);
            dimension=new DimensionAligned();
        }
        double lineDx=second.X-first.X,lineDy=second.Y-first.Y;
        double measurement=double.Hypot(lineDx,lineDy);
        if(!double.IsFinite(measurement) || measurement<=0)throw new InvalidDataException("Collapsed dimension picture");
        double ux=lineDx/measurement,uy=lineDy/measurement;
        var normal=new XYZ(-uy,ux,0);
        var middle=new XYZ(first.X/2+second.X/2,first.Y/2+second.Y/2,0)+normal*request.Height;
        var tick=new XYZ(ux-uy,uy+ux,0)*(request.Height/2);
        var block=new BlockRecord(blockName) { IsAnonymous=true };
        void Add(Entity entity) {
            entity.Layer=layer;entity.Color=new Color((short)request.Color);entity.LineWeight=LineWeightType.W25;
            block.Entities.Add(entity);
        }
        Add(Line(first,second));Add(Line(first-tick,first+tick));Add(Line(second-tick,second+tick));
        Check(middle);
        Add(new MText {
            Value=(diameter?@"\U+2205":"")+measurement.ToString("F2",CultureInfo.InvariantCulture),InsertPoint=middle,
            Height=request.Height,RectangleWidth=measurement,HorizontalWidth=measurement,
            VerticalHeight=2.5,RectangleHeight=0,AttachmentPoint=AttachmentPointType.MiddleCenter,
            AlignmentPoint=new XYZ(ux,uy,0),LineSpacing=1,LineSpacingStyle=LineSpacingStyleType.AtLeast,Style=textStyle
        });
        if(dimension is DimensionAligned aligned) {
            aligned.FirstPoint=a;aligned.SecondPoint=b;aligned.DefinitionPoint=location;
        }
        dimension.TextMiddlePoint=middle;dimension.Text="";dimension.AttachmentPoint=AttachmentPointType.MiddleCenter;
        dimension.Flags|=DimensionType.BlockReference|DimensionType.TextUserDefinedLocation;
        dimension.Style=style;dimension.Block=block;dimension.Layer=layer;
        // Explicit entity-local DSTYLE records avoid reflection in the AOT writer.
        // Preserve the selected shared style while retaining the app's dimension settings.
        var overrides=dimension.ExtendedData.TryAdd(AppId.DefaultName,new ExtendedData());
        overrides.Records.AddRange(new ExtendedDataRecord[] {
            new ExtendedDataString("DSTYLE"),new ExtendedDataControlString(false),
            new ExtendedDataInteger16(75),new ExtendedDataInteger16(1),
            new ExtendedDataInteger16(76),new ExtendedDataInteger16(1),
            new ExtendedDataInteger16(142),new ExtendedDataReal(request.Height*.5),
            new ExtendedDataInteger16(140),new ExtendedDataReal(request.Height),
            new ExtendedDataInteger16(40),new ExtendedDataReal(1),
            new ExtendedDataControlString(true)
        });
        dimension.Color=new Color((short)request.Color);dimension.LineWeight=LineWeightType.W25;
        return dimension;
    }

    private static XYZ P(DraftPoint p)=>new(p.X,p.Y,0);
    private static void Check(XYZ p) {
        if(!double.IsFinite(p.X) || !double.IsFinite(p.Y))throw new InvalidDataException("Nonfinite dimension picture");
    }
    private static Line Line(XYZ a,XYZ b) {Check(a);Check(b);return new Line {StartPoint=a,EndPoint=b};}
}
