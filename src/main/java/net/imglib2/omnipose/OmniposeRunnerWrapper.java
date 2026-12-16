/*-
 * #%L
 * Running Omnipose from Java with Appose, using ImgLib2 data structure.
 * %%
 * Copyright (C) 2026 Appose developpers
 * %%
 * Redistribution and use in source and binary forms, with or without modification,
 * are permitted provided that the following conditions are met:
 * 
 * 1. Redistributions of source code must retain the above copyright notice, this
 *    list of conditions and the following disclaimer.
 * 
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 * 
 * 3. Neither the name of the ImgLib2 nor the names of its contributors
 *    may be used to endorse or promote products derived from this software without
 *    specific prior written permission.
 * 
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
 * ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
 * WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED.
 * IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT,
 * INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING,
 * BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
 * DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF
 * LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE
 * OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED
 * OF THE POSSIBILITY OF SUCH DAMAGE.
 * #L%
 */
package net.imglib2.omnipose;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleConsumer;

import org.apposed.appose.BuildException;
import org.apposed.appose.TaskException;

import net.imglib2.RandomAccessibleInterval;
import net.imglib2.omnipose.util.AxisInfo;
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
 * outputs. The per-time-point outputs are copied out of their shared-memory
 * blocks by the runner, so the returned images are plain images, valid
 * indefinitely.
 * <p>
 * Warning: Since {@link Views#stack} always stacks the time axis last, the
 * input is first permuted into a canonical view with the time axis last. This
 * allows us dealing with non-IJ orders such as XYTZ. The flows output keeps the
 * XYCT order that Omnipose uses for its own outputs, regardless of the input
 * order.
 * <p>
 * Cancellation: if a cancel check is supplied, it is polled before each time
 * point. When it trips, the loop stops and the output collected so far is
 * returned (or null if no time point completed). The in-flight time point
 * always runs to completion.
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
		if ( axisInfo.t() < 0 )
			throw new IllegalArgumentException( "This wrapper process timepoints sequentially, so the input must have a time axis." );

		// Canonicalize the input so that the time axis is last.
		final int nDims = input.numDimensions();
		final boolean permuted = axisInfo.t() != nDims - 1;
		final RandomAccessibleInterval< T > inputCanon = Views.zeroMin( permuted
				? Views.permute( input, axisInfo.t(), nDims - 1 )
				: input );
		final AxisInfo axisInfoCanon = permuted
				? axisInfo.permute( axisInfo.t(), nDims - 1 )
				: axisInfo;

		final AxisInfo axisInfoLabels = axisInfo.removeChannelDim();
		final AxisInfo axisInfoFlows = axisInfoCanon.removeChannelDim().insertChannelDim( 2 );

		final List< RandomAccessibleInterval< R > > labelsSlices = new ArrayList<>();
		final List< RandomAccessibleInterval< UnsignedByteType > > flowsSlices =
				params.computeFlows ? new ArrayList<>() : null;
		long nObjectsTotal = 0;

		final long nT = axisInfoCanon.nTimePoints( inputCanon );
		final AxisInfo axisInfoNoT = axisInfoCanon.removeTimeDim();
		for ( long t = 0; t < nT; t++ )
		{
			if ( cancelCheck != null && cancelCheck.getAsBoolean() )
				break; // Canceled: return the output collected so far.

			final RandomAccessibleInterval< T > inputT = Views.hyperSlice( inputCanon, axisInfoCanon.t(), t );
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

		// The stacked output has the time axis last. Restore the axis order.
		final RandomAccessibleInterval< R > labelsStacked = Views.stack( labelsSlices );
		final RandomAccessibleInterval< R > labels = axisInfoLabels.t() == labelsStacked.numDimensions() - 1
				? labelsStacked
				: Views.permute( labelsStacked, labelsStacked.numDimensions() - 1, axisInfoLabels.t() );

		return new OmniposeOutput<>(
				labels,
				axisInfoLabels,
				params.computeFlows ? Views.stack( flowsSlices ) : null,
				params.computeFlows ? axisInfoFlows : null,
				nObjectsTotal );
	}
}
