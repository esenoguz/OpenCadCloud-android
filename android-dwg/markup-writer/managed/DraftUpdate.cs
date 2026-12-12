using System;
using System.IO;
using System.Linq;
using System.Text;
using ACadSharp;
using ACadSharp.Entities;
using CSMath;

// Candidate generation only. The protected container transaction must authorize
// the source bytes before any result can be published.
internal static class DraftUpdate
{
    internal static void CheckProtectedFields(Entity source,ACadSharp.IO.Templates.CadEntityTemplate candidate)
    {
        var changed=candidate.CadObject;
        if(source.Handle!=changed.Handle || source.GetType()!=changed.GetType())throw new InvalidDataException("Draft identity changed");
        var color=changed.Color;
        try {
            changed.Color=source.Color;
            if(source is Line line && changed is Line updated) {
                var start=updated.StartPoint;var end=updated.EndPoint;
                try {updated.StartPoint=line.StartPoint;updated.EndPoint=line.EndPoint;SelectedDonor.CheckEntityFields(source,candidate);}
                finally {updated.StartPoint=start;updated.EndPoint=end;}
            } else if(source is LwPolyline poly && changed is LwPolyline edited) {
                if(edited.Vertices.Any(v=>v.Bulge!=0 || v.StartWidth!=0 || v.EndWidth!=0 || v.Id!=0))
                    throw new InvalidDataException("Draft update introduced protected vertex data");
                var vertices=edited.Vertices.ToArray();bool closed=edited.IsClosed;
                try {
                    edited.Vertices.Clear();edited.Vertices.AddRange(poly.Vertices);edited.IsClosed=poly.IsClosed;
                    SelectedDonor.CheckEntityFields(source,candidate);
                } finally {edited.Vertices.Clear();edited.Vertices.AddRange(vertices);edited.IsClosed=closed;}
            } else throw new InvalidDataException("Unexpected draft update type");
        } finally {changed.Color=color;}
    }
    internal static SelectedDonor.Sections PreparePrimitive(CadDocument document,DraftRequest request,
        Encoding encoding,int maximumBytes)
    {
        if(request.Operation!=4 || !document.TryGetCadObject(request.Target,out Entity entity) ||
            !DraftEditPolicy.Primitive(document,entity) ||
            !(entity is Line && request.Kind==DraftKind.Line || entity is LwPolyline && request.Kind==DraftKind.Polyline))
            throw new InvalidDataException("Draft update target is not an editable matching primitive");
        var originalColor=entity.Color;
        var line=entity as Line;var poly=entity as LwPolyline;
        var start=line?.StartPoint??XYZ.Zero;var end=line?.EndPoint??XYZ.Zero;
        var vertices=poly?.Vertices.ToArray();var flags=poly?.Flags;
        try {
            entity.Color=new Color((short)request.Color);
            if(line!=null) {
                line.StartPoint=new XYZ(request.Points[0].X,request.Points[0].Y,0);
                line.EndPoint=new XYZ(request.Points[1].X,request.Points[1].Y,0);
            } else {
                poly.Vertices.Clear();
                foreach(var point in request.Points)poly.Vertices.Add(new LwPolyline.Vertex(new XY(point.X,point.Y)));
                poly.IsClosed=request.Closed;
            }
            return SelectedDonor.Build(document,new[]{document.ModelSpace.Handle,entity.Handle},encoding,maximumBytes);
        } finally {
            entity.Color=originalColor;
            if(line!=null) {line.StartPoint=start;line.EndPoint=end;}
            else {poly.Vertices.Clear();poly.Vertices.AddRange(vertices);poly.Flags=flags.Value;}
        }
    }
}
