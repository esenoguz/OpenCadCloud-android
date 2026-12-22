using System;
using System.IO;
using System.Diagnostics;
using System.Text;

internal static class Ac21Trace
{
    static StreamWriter writer;
    static string tracePath;
    [Conditional("CG_AC21_QUALIFICATION")]
    public static void Mark(string output,string stage)
    {
        // Qualification-only, per-job capability. No source data or paths.
        var path=Path.Combine(Path.GetDirectoryName(output),"markups.json");
        if(tracePath!=path) {
            writer?.Dispose();
            writer=new StreamWriter(JobFiles.Create(path),Encoding.UTF8);
            tracePath=path;
        }
        writer.WriteLine("{\"stage\":\""+stage+"\",\"managedBytes\":"+GC.GetTotalMemory(false)+"}");
        writer.Flush();
    }
}
