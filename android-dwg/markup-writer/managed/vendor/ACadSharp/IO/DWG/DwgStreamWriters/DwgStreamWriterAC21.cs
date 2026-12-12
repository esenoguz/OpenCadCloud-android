using System.IO;
using System.Text;

namespace ACadSharp.IO.DWG
{
 internal class DwgStreamWriterAC21 : DwgStreamWriterAC18
 {
  private static readonly Encoding StrictUnicode = new UnicodeEncoding(false, false, true);
  public DwgStreamWriterAC21(Stream stream, Encoding encoding) : base(stream, encoding) { }
  public override void WriteVariableText(string value)
  {
   value ??= string.Empty;
   if (value.Length > ushort.MaxValue) throw new InvalidDataException("DWG text exceeds 16-bit code-unit count");
   byte[] bytes = StrictUnicode.GetBytes(value);
   base.WriteBitShort(unchecked((short)value.Length));
   base.WriteBytes(bytes);
  }
  public override void WriteTextUnicode(string value)
  {
   value ??= string.Empty;
   if (value.Length >= ushort.MaxValue) throw new InvalidDataException("DWG terminated text exceeds 16-bit code-unit count");
   byte[] bytes = StrictUnicode.GetBytes(value);
   this.WriteRawShort(unchecked((short)(value.Length + 1)));
   this.WriteBytes(bytes);
   base.Stream.WriteByte(0);
   base.Stream.WriteByte(0);
  }
 }
}
