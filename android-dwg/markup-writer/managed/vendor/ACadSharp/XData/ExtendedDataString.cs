namespace ACadSharp.XData
{
	public class ExtendedDataString : ExtendedDataRecord<string>
	{
		private string _dwgOriginalValue;
		private bool _dwgTerminated = true;
		internal bool DwgUnicodeTerminated => this.Value != this._dwgOriginalValue || this._dwgTerminated;
		internal void BindDwgUnicodeTerminator(bool terminated)
		{
			this._dwgOriginalValue = this.Value;
			this._dwgTerminated = terminated;
		}
		public ExtendedDataString(string value) : base(DxfCode.ExtendedDataAsciiString, value)
		{
		}
	}
}
