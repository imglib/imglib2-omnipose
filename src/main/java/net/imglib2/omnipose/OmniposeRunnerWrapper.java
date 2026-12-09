package net.imglib2.omnipose;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleConsumer;

import org.apposed.appose.BuildException;
import org.apposed.appose.TaskException;

import net.imglib2.RandomAccessibleInterval;
import net.imglib2.appose.util.AxisInfo;
import net.imglib2.type.NativeType;
import net.imglib2.type.numeric.IntegerType;
import net.imglib2.type.numeric.RealType;
import net.imglib2.type.numeric.integer.UnsignedByteType;
import net.imglib2.view.Views;

/**
 * A utility wrapper around {@link OmniposeRunner} that allows to process a time
 * series sequentially, and report progress.
 * <p>
 * This exists because normally we cannot send a XYZT or XYCZT image to Python.
 * Each time-point is sent to Omnipose as a separate task, and the results are
 * stacked back in a single image: {@link Views#stack} over the per-time-point
 * outputs. No pixel data is copied: the output of this method is a view over
 * the managed shared-memory regions returned by the tasks, which stay valid
 * while the returned {@link OmniposeOutput} is referenced.
 * <p>
 * Caveat: {@link Views#stack} stacks the time axis last, regardless of its
 * position in the input image. This is the expected order for XY(T) and
 * XYC(T)Z(T) images, but not for exotic axis orders.
 * <p>
 * Cancellation: if a cancel check is supplied, it is polled before each
 * time point. When it trips, the loop stops and the output collected so far
 * is returned (or null if no time point completed). The in-flight time
 * point always runs to completion.
 * <p>
 * This class must be considered a WIP, as normally I should find a way to
 * generalize it so that it can handle any runner, not just OmniposeRunner.
 *
 * @author Jean-Yves Tinevez
 */
public class OmniposeRunnerWrapper
{

	private final OmniposeRunner runner;

	private final DoubleConsumer progressListener;

	private final BooleanSupplier cancelCheck;

	public OmniposeRunnerWrapper( final OmniposeRunner runner, final DoubleConsumer progressListener )
	{
		this( runner, progressListener, null );
	}

	public OmniposeRunnerWrapper( final OmniposeRunner runner, final DoubleConsumer progressListener, final BooleanSupplier cancelCheck )
	{
		this.runner = runner;
		this.progressListener = progressListener;
		this.cancelCheck = cancelCheck;
	}

	public < T extends RealType< T > & NativeType< T >, R extends IntegerType< R > & NativeType< R > > OmniposeOutput< R > run(
			final RandomAccessibleInterval< T > input,
			final AxisInfo axisInfo,
			final R outputType,
			final OmniposeParameters params ) throws InterruptedException, TaskException, BuildException
	{
		if ( axisInfo.T() < 0 )
			throw new IllegalArgumentException( "This wrapper process timepoints sequentially, so the input must have a time axis." );

		final AxisInfo axisInfoLabels = axisInfo.removeChannelDim();
		final AxisInfo axisInfoFlows = axisInfoLabels.insertChannelDim( 2 );

		final List< RandomAccessibleInterval< R > > labelsSlices = new ArrayList<>();
		final List< RandomAccessibleInterval< UnsignedByteType > > flowsSlices =
				params.computeFlows ? new ArrayList<>() : null;
		long nObjectsTotal = 0;

		final long nT = axisInfo.nTimePoints( input );
		final AxisInfo axisInfoNoT = axisInfo.removeTimeDim();
		for ( long t = 0; t < nT; t++ )
		{
			if ( cancelCheck != null && cancelCheck.getAsBoolean() )
				break; // Canceled: return the output collected so far.

			final RandomAccessibleInterval< T > inputT = Views.hyperSlice( input, axisInfo.T(), t );
			runner.setInput( inputT, axisInfoNoT, outputType );
			runner.run( params );

			final OmniposeOutput< R > output = runner.getOutput();
			labelsSlices.add( output.labels );
			if ( params.computeFlows )
				flowsSlices.add( output.flows );
			nObjectsTotal += output.nObjects >= 0 ? output.nObjects : 0;

			progressListener.accept( ( double ) ( t + 1 ) / nT );
		}

		if ( labelsSlices.isEmpty() )
			return null; // Canceled before any time point completed.

		return new OmniposeOutput<>(
				Views.stack( labelsSlices ),
				axisInfoLabels,
				params.computeFlows ? Views.stack( flowsSlices ) : null,
				params.computeFlows ? axisInfoFlows : null,
				nObjectsTotal );
	}
}
