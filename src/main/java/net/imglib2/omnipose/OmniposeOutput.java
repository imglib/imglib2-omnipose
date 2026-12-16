package net.imglib2.omnipose;

import net.imglib2.RandomAccessibleInterval;
import net.imglib2.omnipose.util.AxisInfo;
import net.imglib2.type.NativeType;
import net.imglib2.type.numeric.IntegerType;
import net.imglib2.type.numeric.integer.UnsignedByteType;
import net.imglib2.type.numeric.integer.UnsignedIntType;
import net.imglib2.type.numeric.integer.UnsignedShortType;

/**
 * Represents the output of Omnipose. Stores masks and flows possibly.
 *
 * @param <T>
 *            the type of the labels output. Can be {@link UnsignedShortType} or
 *            {@link UnsignedIntType} if N labels > 65k.
 */
public class OmniposeOutput< T extends IntegerType< T > & NativeType< T > >
{

	/**
	 * The labels output from Omnipose. Can be {@link UnsignedShortType} or
	 * {@link UnsignedIntType}.
	 */
	public final RandomAccessibleInterval< T > labels;

	/**
	 * The flows output from Omnipose. Always 3 channels. Can be null if the
	 * flows were not returned by Omnipose.
	 */
	public final RandomAccessibleInterval< UnsignedByteType > flows;

	/**
	 * The axes of the labels output.
	 */
	public final AxisInfo axesLabels;

	/**
	 * The axes of the flows output. Can be null if the flows were not returned
	 * by Omnipose.
	 * <p>
	 * Note that the flows always come in the XYCT axis order (XYC for a single
	 * time point), which is the order Omnipose uses for its own outputs,
	 * regardless of the axis order of the input image. The flows are not
	 * permuted back to the input order the way the labels are.
	 */
	public final AxisInfo axesFlows;

	/**
	 * The number of objects found in the labels, as reported by the Python
	 * script. Can be -1 if it is unknown (e.g. the script did not report it).
	 * For the wrapper (one output per time point), this is the sum over time
	 * points.
	 */
	public final long nObjects;

	public OmniposeOutput( final RandomAccessibleInterval< T > labels, final AxisInfo axesLabels )
	{
		this( labels, axesLabels, null, null, -1 );
	}

	public OmniposeOutput( final RandomAccessibleInterval< T > labels, final AxisInfo axesLabels, final RandomAccessibleInterval< UnsignedByteType > flows, final AxisInfo axesFlows, final long nObjects )
	{
		this.labels = labels;
		this.axesLabels = axesLabels;
		this.flows = flows;
		this.axesFlows = axesFlows;
		this.nObjects = nObjects;
	}
}
