using CSUtilities.Converters;
using System.IO;
using System.Text;

namespace ACadSharp.IO.DWG
{
 internal class DwgStreamReaderAC21 : DwgStreamReaderAC18
 {
  private static readonly Encoding StrictUnicode = new UnicodeEncoding(false, false, true);
  public DwgStreamReaderAC21(Stream stream, bool resetPosition) : base(stream, resetPosition) { }
  public override string ReadTextUnicode()
  {
   int units = (ushort)this.ReadShort<LittleEndianConverter>();
   if (units == 0) return string.Empty;
   string value = this.ReadString(checked(units * 2), StrictUnicode);
   // Only an actual terminal NUL is padding; culture comparisons can ignore NUL.
   return value.Length > 0 && value[value.Length - 1] == '\0' ? value.Substring(0, value.Length - 1) : value;
  }
  public override string ReadVariableText()
  {
   int units = (ushort)this.ReadBitShort();
   // A 16-bit code-unit count requires up to 131070 bytes, not a signed short.
   return units == 0 ? string.Empty : this.ReadString(checked(units * 2), StrictUnicode);
  }
 }
}
