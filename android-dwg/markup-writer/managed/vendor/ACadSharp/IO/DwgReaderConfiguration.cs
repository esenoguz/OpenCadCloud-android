using System;

namespace ACadSharp.IO;

/// <summary>
/// Configuration for reading DWG files.
/// </summary>
public class DwgReaderConfiguration : CadReaderConfiguration
{
	// OpenCadCloud donor qualification only; normal readers retain no extra reference list.
	internal bool CaptureBlockReferenceOrder { get; set; }
	internal bool CaptureEntityEncoding { get; set; }

	/// <summary>
	/// Use the Standard Cycling Redundancy Check to verify the integrity of the file, default value is set to false.
	/// </summary>
	/// <remarks>
	/// DWG file format uses a modification of a standard Cyclic Redundancy Check as an error detecting mechanism, 
	/// if this flag is enabled the reader will perform this verification to detect any possible error, but it will greatly increase the reading time.
	/// </remarks>
	[Obsolete("This property is obsolete and will be removed in future versions.")]
	public bool CrcCheck { get; set; } = false;

	/// <summary>
	/// If set to false the reader will skip the summary info section.
	/// </summary>
	/// <value>
	/// default: true
	/// </value>
	public bool ReadSummaryInfo { get; set; } = true;
}
