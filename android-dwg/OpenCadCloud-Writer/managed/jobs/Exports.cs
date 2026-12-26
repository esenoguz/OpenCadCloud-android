using System;
using System.Runtime.InteropServices;

internal static class Exports
{
    [UnmanagedCallersOnly(EntryPoint="cg_acadsharp_draft_delete")]
    public static IntPtr DeletePrimitive(IntPtr input,IntPtr output,ulong target)
    {
        try {ManagedAnnotationJob.DeletePrimitive(Marshal.PtrToStringUTF8(input),Marshal.PtrToStringUTF8(output),target);return IntPtr.Zero;}
        catch(Exception error) {return Marshal.StringToCoTaskMemUTF8(error.Message);}
    }
    [UnmanagedCallersOnly(EntryPoint="cg_acadsharp_draft_write")]
    public static IntPtr WritePrimitive(IntPtr input,IntPtr output,IntPtr payload,int length,int color,ulong target)
    {
        try {
            if(length<1 || length>32768 || payload==IntPtr.Zero || target>long.MaxValue)
                throw new ArgumentException("Invalid drafting request");
            var bytes=new byte[length];Marshal.Copy(payload,bytes,0,length);
            if(target==0)ManagedAnnotationJob.AddPrimitive(Marshal.PtrToStringUTF8(input),Marshal.PtrToStringUTF8(output),bytes,color);
            else ManagedAnnotationJob.UpdatePrimitive(Marshal.PtrToStringUTF8(input),Marshal.PtrToStringUTF8(output),bytes,target,color);
            return IntPtr.Zero;
        } catch(Exception error) {return Marshal.StringToCoTaskMemUTF8(error.Message);}
    }
    [UnmanagedCallersOnly(EntryPoint="cg_acadsharp_draft_list")]
    public static IntPtr ListDrawings(IntPtr input,IntPtr output)
    {
        try {ManagedAnnotationJob.ListDrawings(Marshal.PtrToStringUTF8(input),Marshal.PtrToStringUTF8(output));return IntPtr.Zero;}
        catch(Exception error) {return Marshal.StringToCoTaskMemUTF8(error.Message);}
    }
    [UnmanagedCallersOnly(EntryPoint="cg_acadsharp_draft_add")]
    public static IntPtr AddPrimitive(IntPtr input,IntPtr output,IntPtr payload,int length,int color)
    {
        try {
            if(length<1 || length>32768 || payload==IntPtr.Zero)
                throw new ArgumentException("Invalid drafting UTF-8 buffer");
            var bytes=new byte[length];Marshal.Copy(payload,bytes,0,length);
            ManagedAnnotationJob.AddPrimitive(Marshal.PtrToStringUTF8(input),Marshal.PtrToStringUTF8(output),bytes,color);
            return IntPtr.Zero;
        } catch(Exception error) {return Marshal.StringToCoTaskMemUTF8(error.Message);}
    }
    [UnmanagedCallersOnly(EntryPoint="cg_acadsharp_annotation_list")]
    public static IntPtr ListAnnotations(IntPtr input,IntPtr output)
    {
        try {ManagedAnnotationJob.List(Marshal.PtrToStringUTF8(input),Marshal.PtrToStringUTF8(output));return IntPtr.Zero;}
        catch(Exception error) {return Marshal.StringToCoTaskMemUTF8(error.Message);}
    }
    [UnmanagedCallersOnly(EntryPoint="cg_acadsharp_annotation_add")]
    public static IntPtr AddAnnotation(IntPtr input,IntPtr output,long createdAt,double x,double y,
        double width,double height,IntPtr text,int textLength,int color)
    {
        try {
            if(textLength<0 || textLength>2048 || text==IntPtr.Zero)
                throw new ArgumentException("Invalid annotation UTF-8 buffer");
            var bytes=new byte[textLength];Marshal.Copy(text,bytes,0,textLength);
            var value=new System.Text.UTF8Encoding(false,true).GetString(bytes);
            ManagedAnnotationJob.Add(Marshal.PtrToStringUTF8(input),Marshal.PtrToStringUTF8(output),
                createdAt,x,y,width,height,value,color);
            return IntPtr.Zero;
        } catch(Exception error) {return Marshal.StringToCoTaskMemUTF8(error.Message);}
    }
    [UnmanagedCallersOnly(EntryPoint="cg_acadsharp_annotation_delete")]
    public static IntPtr DeleteAnnotation(IntPtr input,IntPtr output,ulong target)
    {
        try {
            ManagedAnnotationJob.Delete(Marshal.PtrToStringUTF8(input),Marshal.PtrToStringUTF8(output),target);
            return IntPtr.Zero;
        } catch(Exception error) {return Marshal.StringToCoTaskMemUTF8(error.Message);}
    }

    [UnmanagedCallersOnly(EntryPoint="cg_acadsharp_annotation_update")]
    public static IntPtr UpdateAnnotation(IntPtr input,IntPtr output,ulong target,double x,double y,
        double width,double height,IntPtr text,int textLength,int color)
    {
        try {
            if(textLength<0 || textLength>2048 || text==IntPtr.Zero)
                throw new ArgumentException("Invalid annotation UTF-8 buffer");
            var bytes=new byte[textLength];Marshal.Copy(text,bytes,0,textLength);
            var value=new System.Text.UTF8Encoding(false,true).GetString(bytes);
            ManagedAnnotationJob.Update(Marshal.PtrToStringUTF8(input),Marshal.PtrToStringUTF8(output),
                target,x,y,width,height,value,color);
            return IntPtr.Zero;
        } catch(Exception error) {return Marshal.StringToCoTaskMemUTF8(error.Message);}
    }

    // UTF-8 paths supplied only by the private writer service. Never throw across JNI.
    [UnmanagedCallersOnly(EntryPoint="cg_markup_repack")]
    public static IntPtr Save(IntPtr input,IntPtr donor,IntPtr output,ulong next,int operation,ulong target)
    {
        try {
            ContainerWriter.Save(Marshal.PtrToStringUTF8(input),Marshal.PtrToStringUTF8(donor),Marshal.PtrToStringUTF8(output),next,operation,target);
            return IntPtr.Zero;
        } catch(Exception error) { return Marshal.StringToCoTaskMemUTF8(error.Message); }
    }
    [UnmanagedCallersOnly(EntryPoint="cg_markup_free")]
    public static void Free(IntPtr message) => Marshal.FreeCoTaskMem(message);

    [UnmanagedCallersOnly(EntryPoint="cg_markup_repack_batch")]
    public static IntPtr SaveBatch(IntPtr input, IntPtr donor, IntPtr output, ulong next, int count, int width)
    {
        try {
            if(count is <2 or >256 || width is not (1 or 6)) throw new ArgumentException("Invalid batch dimensions");
            ContainerWriter.Save(Marshal.PtrToStringUTF8(input), Marshal.PtrToStringUTF8(donor),
                Marshal.PtrToStringUTF8(output), next, 3, 0, count, width);
            return IntPtr.Zero;
        } catch(Exception error) { return Marshal.StringToCoTaskMemUTF8(error.Message); }
    }
}
