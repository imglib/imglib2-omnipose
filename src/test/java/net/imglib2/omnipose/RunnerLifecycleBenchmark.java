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

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import org.apposed.appose.BuildException;
import org.apposed.appose.BuildListener;
import org.apposed.appose.TaskEvent;
import org.apposed.appose.TaskException;

import ij.IJ;
import ij.ImagePlus;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.omnipose.util.AxisInfo;
import net.imglib2.img.Img;
import net.imglib2.img.display.imagej.ImageJFunctions;
import net.imglib2.type.NativeType;
import net.imglib2.type.numeric.RealType;
import net.imglib2.type.numeric.integer.UnsignedShortType;
import net.imglib2.view.Views;

import java.util.Collections;

/**
 * Measure that we actually reuse the env AND the worker across multiple runs.
 */
public class RunnerLifecycleBenchmark
{

	/** One recorded listener event. */
	private record Event( double seconds, String source, String text )
	{}

	private static final List< Event > EVENTS = new ArrayList<>();

	private static long t0 = System.nanoTime();

	/** The name of the phase we are in, for annotating events. */
	private static String phase = "STARTUP";

	private static void mark( final String newPhase )
	{
		phase = newPhase;
		log( "--- " + newPhase );
	}

	private static void log( final String text )
	{
		final double seconds = ( System.nanoTime() - t0 ) / 1e9;
		EVENTS.add( new Event( seconds, phase, text ) );
		System.out.println( String.format( "[ %8.3f ] %-28s %s", seconds, phase, text ) );
	}

	private static final BuildListener buildListener = new BuildListener()
	{
		@Override
		public void buildStarted( final String envName )
		{
			log( "BUILD_STARTED " + envName );
		}

		@Override
		public void buildProgress( final String envName, final String title, final long current, final long maximum )
		{
			log( "BUILD_PROGRESS " + title + " " + current + "/" + maximum );
		}

		@Override
		public void buildOutput( final String envName, final String text )
		{
			log( "BUILD_OUTPUT " + text );
		}

		@Override
		public void buildError( final String envName, final String text )
		{
			log( "BUILD_ERROR " + text );
		}

		@Override
		public void buildFinished( final String envName, final Throwable error )
		{
			log( "BUILD_FINISHED " + ( error == null ? "ok" : error.getMessage() ) );
		}
	};

	private static final Consumer< TaskEvent > taskListener = event -> {
		final String type = event.responseType.name();
		final String detail = event.message != null && !event.message.isEmpty()
				? event.message
				: ( event.maximum > 0 ? "progress " + event.current + "/" + event.maximum : "" );
		log( "TASK_" + type + ( detail.isEmpty() ? "" : " " + detail ) );
	};

	/**
	 * Builds an XYT image that repeats the given XY image {@code nT} times.
	 */
	private static < T extends RealType< T > & NativeType< T > > RandomAccessibleInterval< T > makeXyt( final RandomAccessibleInterval< T > img, final int nT )
	{
		return Views.stack( Collections.nCopies( nT, img ) );
	}

	/**
	 * One simulated plugin session: create the runner (dialog opened), init,
	 * setInput, run (preview), and close (dialog dismissed).
	 */
	private static < T extends RealType< T > & NativeType< T > > void session(
			final String name,
			final RandomAccessibleInterval< T > img,
			final OmniposeParameters params ) throws BuildException, IOException, InterruptedException, TaskException
	{
		mark( name + ": create" );
		final OmniposeRunner runner = OmniposeRunner.create( buildListener, taskListener, params.torchVersion );

		mark( name + ": init" );
		runner.init();

		mark( name + ": setInput" );
		runner.setInput( img, AxisInfo.XY );

		mark( name + ": run" );
		runner.run( params );
		final OmniposeOutput< UnsignedShortType > out = runner.getOutput();
		log( "Output: " + out.labels );

		mark( name + ": close" );
		runner.close();
	}

	public static < T extends RealType< T > & NativeType< T > > void main( final String[] args ) throws IOException, BuildException, InterruptedException, TaskException
	{
		final String imagePath = "samples/20230331_washed_XY1.ome-1_stabilized_cropped-t61-crop1.tif";
		final ImagePlus imp = IJ.openImage( imagePath );
		final Img< T > img = ImageJFunctions.wrap( imp );

		final OmniposeParameters params = OmniposeParameters.builder()
				.model( OmniposeBuiltinModels.BACT_PHASE_AFFINITY )
				.channels( 1, 0 )
				.computeFlows( false )
				.torchVersion( "cpu" )
				.build();

		log( "Benchmark start." );

		session( "SESSION 1 (first dialog)", img, params );
		session( "SESSION 2 (second dialog)", img, params );
		session( "SESSION 3 (third dialog)", img, params );

		// Compare the two ways of processing a time series: one task for the
		// whole stack (Python fakes the time axis as Z), or one task per
		// time point (what the plugin does, to get a predictable progress
		// bar). The price of the second one is what we want to know.
		final int nT = 5;
		final RandomAccessibleInterval< T > xyt = makeXyt( img, nT );

		mark( "XYT single task" );
		{
			final OmniposeRunner runner = OmniposeRunner.create( buildListener, taskListener, params.torchVersion );
			final long start = System.nanoTime();
			runner.setInput( xyt, AxisInfo.XYT );
			runner.run( params );
			log( String.format( "XYT single-task total: %.2f s", ( System.nanoTime() - start ) / 1e9 ) );
			runner.close();
		}

		mark( "XYT per time point" );
		{
			final OmniposeRunner runner = OmniposeRunner.create( buildListener, taskListener, params.torchVersion );
			final OmniposeRunnerWrapper wrapper = new OmniposeRunnerWrapper( runner, d -> {} );
			final long start = System.nanoTime();
			final OmniposeOutput< UnsignedShortType > out = wrapper.run( xyt, AxisInfo.XYT, new UnsignedShortType(), params );
			log( String.format( "XYT per-time-point total: %.2f s", ( System.nanoTime() - start ) / 1e9 ) );
			log( "Output: " + out.labels );
			runner.close();
		}

		mark( "SUMMARY" );
		System.out.println( "\nFull event timeline (deltas):" );
		double previous = 0.;
		for ( final Event e : EVENTS )
		{
			System.out.println( String.format( "[ %8.3f ] +%7.3f %-28s %s", e.seconds, e.seconds - previous, e.source, e.text ) );
			previous = e.seconds;
		}
	}
}
