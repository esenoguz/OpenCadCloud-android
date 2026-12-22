using System.IO;

namespace ACadSharp.IO.DWG
{
	/// <summary>
	/// <see cref="DwgLZ77AC21Decompressor"/>
	/// </summary>
	internal class DwgLZ77AC21Compressor : ICompressor
	{
		private readonly int[] _last = new int[65536];
		private readonly System.Collections.Generic.List<(int Position,int Length,int Distance)> _matches = new();
		private static readonly byte[][] LiteralPermutations = CreateLiteralPermutations();
		private static byte[][] CreateLiteralPermutations()
		{
			var decoder=new DwgLZ77AC21Decompressor();
			var indices=new byte[32];for(int i=0;i<32;i++)indices[i]=(byte)i;
			var result=new byte[33][];
			for(int n=1;n<=32;n++) {result[n]=new byte[n];decoder.PermuteLiteral(indices,result[n],n);}
			return result;
		}
		public void CompressMatches(byte[] source,int offset,int size,Stream destination)
		{
			System.ArgumentNullException.ThrowIfNull(source);
			System.ArgumentNullException.ThrowIfNull(destination);
			if(offset<0 || size<0 || offset>source.Length-size)throw new System.ArgumentOutOfRangeException(nameof(size));
			var matches=_matches;matches.Clear();
			var last=_last;System.Array.Fill(last,-1);
			int end=offset+size;
			for(int p=offset;p+4<=end;) {
				uint key=(uint)(source[p]|source[p+1]<<8|source[p+2]<<16|source[p+3]<<24);
				int hash=(int)(unchecked(key*2654435761U)>>16),previous=last[hash];last[hash]=p;
				int length=0;
				bool chained=matches.Count>0 && p==matches[^1].Position+matches[^1].Length;
				int maximum=chained && previous>=offset && p-previous<=4096?50:18;
				if(p-offset>=8 && previous>=offset && p-previous<=8192)
					while(length<maximum && p+length<end && source[previous+length]==source[p+length])length++;
				if(length>=5) {matches.Add((p,length,p-previous));p+=length;} else p++;
			}
			if(matches.Count==0) {Compress(source,offset,size,destination);return;}
			Compress(source,offset,matches[0].Position-offset,destination);
			for(int i=0;i<matches.Count;i++) {
				var match=matches[i];int following=i+1<matches.Count?matches[i+1].Position:end;
				int literalStart=match.Position+match.Length,literalLength=following-literalStart;
				int attached=literalLength<8?literalLength:0,distance=match.Distance-1;
				bool longMatch=match.Length>18;
				destination.WriteByte((byte)(longMatch?0xf0|((match.Length-19)&15):0x10|(match.Length-3)));
				destination.WriteByte((byte)distance);
				destination.WriteByte((byte)(((distance>>8)<<3)|attached|(longMatch&&match.Length>=35?128:0)));
				if(attached!=0)WriteLiteralBytes(source,literalStart,attached,destination);
				else if(literalLength!=0)Compress(source,literalStart,literalLength,destination);
			}
		}
		public void Compress(byte[] source, int offset, int totalSize, Stream dest)
		{
			System.ArgumentNullException.ThrowIfNull(source);
			System.ArgumentNullException.ThrowIfNull(dest);
			if (offset < 0 || totalSize < 0 || offset > source.Length - totalSize)
				throw new System.ArgumentOutOfRangeException(nameof(totalSize));
			if (totalSize == 0) return;
			// A literal-only stream is legal LZ77. Keep memory bounded to one
			// permutation block; match compression can be added independently.
			if (totalSize < 8) {
				dest.WriteByte(0x20); dest.WriteByte(0); dest.WriteByte(0);
				dest.WriteByte((byte)totalSize);
			} else if (totalSize < 23) dest.WriteByte((byte)(totalSize - 8));
			else {
				dest.WriteByte(15);
				int remaining = totalSize - 23;
				dest.WriteByte((byte)System.Math.Min(255, remaining));
				if (remaining >= 255) {
					remaining -= 255;
					while (remaining >= 65535) {
						dest.WriteByte(255); dest.WriteByte(255); remaining -= 65535;
					}
					dest.WriteByte((byte)remaining); dest.WriteByte((byte)(remaining >> 8));
				}
			}
			WriteLiteralBytes(source,offset,totalSize,dest);
		}
		private static void WriteLiteralBytes(byte[] source,int offset,int totalSize,Stream dest)
		{
			System.Span<byte> block=stackalloc byte[32];
			for (int position = 0; position < totalSize;) {
				int count = System.Math.Min(32, totalSize - position);
				var permutation=LiteralPermutations[count];
				for (int i = 0; i < count; i++) block[permutation[i]] = source[offset + position + i];
				dest.Write(block.Slice(0,count)); position += count;
			}
		}
	}
}
