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
import org.apposed.appose.TaskEvent;
import org.apposed.appose.TaskException;

import ij.IJ;
import ij.ImageJ;
import ij.ImagePlus;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.omnipose.util.AxisInfo;
import net.imglib2.img.Img;
import net.imglib2.img.array.ArrayImgs;
import net.imglib2.img.display.imagej.ImageJFunctions;
import net.imglib2.type.NativeType;
import net.imglib2.type.numeric.RealType;
import net.imglib2.type.numeric.integer.UnsignedByteType;
import net.imglib2.type.numeric.integer.UnsignedIntType;
import net.imglib2.type.numeric.integer.UnsignedShortType;

public class BasicUsage
{

	public static void main( final String[] args ) throws BuildException, IOException, InterruptedException, TaskException
	{
		try
		{
			basicUsage( args );
			outputType( args );
			omniposeRunner( args );
		}
		catch ( final Exception e )
		{
			e.printStackTrace();
		}
	}

	public static < T extends RealType< T > & NativeType< T > > void outputType( final String[] args ) throws BuildException, IOException, InterruptedException, TaskException
	{
		final ImagePlus imp = IJ.openImage( "samples/20230331_washed_XY1.ome-1_stabilized_cropped-t61.tif" );
		final Img< T > img = ImageJFunctions.wrap( imp );

		final RandomAccessibleInterval< T > input = img;
		final AxisInfo inputAxes = AxisInfo.XY;
		final Consumer< TaskEvent > listener = TaskListeners.STD;
		final OmniposeParameters params = OmniposeParameters.builder()
				.model( OmniposeBuiltinModels.BACT_PHASE_AFFINITY )
				.channels( 1, 0 )
				.computeFlows( true )
				.torchVersion( "cpu" )
				.build();

		final OmniposeOutput< UnsignedIntType > output = Omnipose.omnipose(
				input,
				inputAxes,
				new UnsignedIntType(),
				params,
				BuildListeners.STD,
				listener );

		@SuppressWarnings( "unused" )
		final RandomAccessibleInterval< UnsignedIntType > labels = output.labels;
		@SuppressWarnings( "unused" )
		final RandomAccessibleInterval< UnsignedByteType > flows = output.flows;

		ImageJFunctions.show( output.labels ).setTitle( "Omnipose output" );
		ImageJFunctions.show( output.flows ).setTitle( "Omnipose flows" );
	}

	public static < T extends RealType< T > & NativeType< T > > void basicUsage( final String[] args ) throws BuildException, IOException, InterruptedException, TaskException
	{
//		final String filePath = "samples/20230331_washed_XY1.ome-1_stabilized_cropped-50-60.tif";
		final String filePath = "samples/20230331_washed_XY1.ome-1_stabilized_cropped-t61.tif";

		// Demo preparation. We use IJ for this one.
		ImageJ.main( args );

		final ImagePlus imp = IJ.openImage( filePath );
		imp.show();
		final Img< T > img = ImageJFunctions.wrap( imp );

		// Input
		final RandomAccessibleInterval< T > input = img;
		// You need to specify the dimensionality of your input
		final AxisInfo inputAxes = AxisInfo.XY;

		// Get messages about installing and processing
		final Consumer< TaskEvent > listener = TaskListeners.STD;

		// Specify the parameters
		final OmniposeParameters params = OmniposeParameters.builder()
				.model( OmniposeBuiltinModels.BACT_PHASE_AFFINITY )
				.channels( 1, 0 )
				.diameter( 17. )
				.computeFlows( true )
				.torchVersion( "cpu" )
				.build();

		final OmniposeOutput< UnsignedShortType > output = Omnipose.omnipose( input, inputAxes, params, BuildListeners.STD, listener );

		final RandomAccessibleInterval< UnsignedShortType > labels = output.labels;
		final RandomAccessibleInterval< UnsignedByteType > flows = output.flows;

		ImageJFunctions.show( labels ).setTitle( "Omnipose output" );
		ImageJFunctions.show( flows ).setTitle( "Omnipose flows" );
	}

	public static void omniposeRunner( final String[] args ) throws BuildException, IOException, InterruptedException, TaskException
	{
		// Create fake images. Replace by your own images here.
		// The constraint is that the images need to have the same dimensions
		// and axes.
		final int nImages = 10;
		final int width = 512;
		final int height = width;
		final AxisInfo axes = AxisInfo.XY;

		final List< RandomAccessibleInterval< UnsignedShortType > > outputImages = new ArrayList<>( nImages );
		final List< RandomAccessibleInterval< UnsignedByteType > > inputImages = new ArrayList<>( nImages );
		for ( int i = 0; i < nImages; i++ )
		{
			final RandomAccessibleInterval< UnsignedByteType > img = ArrayImgs.unsignedBytes( width, height );
			inputImages.add( img );
		}

		// Specify the parameters for Omnipose. Adjust to your needs.
		final OmniposeParameters params = OmniposeParameters.builder()
				.model( OmniposeBuiltinModels.CYTO2 )
				.channels( 1, 0 )
				.computeFlows( true )
				.build();

		// Time everything.
		long startTime = System.currentTimeMillis();

		// Now we create the Omnipose runner and use it in a
		// try-with-resources block. This way we are sure that the shared tmp
		// images are and the Omnipose runner are properly closed and cleaned up
		// after use.

		final OmniposeRunner runner = OmniposeRunner.create( BuildListeners.STD, TaskListeners.VOID, params.torchVersion );

		try (runner)
		{
			// Initialize the runner. This will deploy the Python environment
			// and script if not already done, and prepare everything for
			// running Omnipose.
			startTime = System.currentTimeMillis();
			runner.init();
			System.out.println( String.format( "Runner initialization time: %.2f seconds", ( System.currentTimeMillis() - startTime ) / 1000. ) );

			// Run Omnipose on each image.
			for ( int i = 0; i < nImages; i++ )
			{
				System.out.println( String.format( "\nProcessing image %d/%d", i + 1, nImages ) );
				final RandomAccessibleInterval< UnsignedByteType > input = inputImages.get( i );

				// Copy the input image to the tmp location.
				startTime = System.currentTimeMillis();
				runner.setInput( input, axes );
				System.out.println( String.format( "Input copy time: %.2f seconds", ( System.currentTimeMillis() - startTime ) / 1000. ) );

				// Run Omnipose. The results will be written in the tmpLabels
				// and tmpFlows images.
				startTime = System.currentTimeMillis();
				runner.run( params );
				System.out.println( String.format( "Omnipose run time: %.2f seconds", ( System.currentTimeMillis() - startTime ) / 1000. ) );

				// Retrieve the output: the pixels are copied out of the
				// shared-memory block the Python worker returned, which is
				// freed right after. The returned image is a plain image,
				// valid indefinitely.
				startTime = System.currentTimeMillis();
				final OmniposeOutput< UnsignedShortType > output = runner.getOutput();
				outputImages.add( output.labels );
				System.out.println( String.format( "Output retrieval time: %.2f seconds", ( System.currentTimeMillis() - startTime ) / 1000. ) );
			}

			startTime = System.currentTimeMillis();
		}
		System.out.println( String.format( "Closing shared resources time: %.2f seconds", ( System.currentTimeMillis() - startTime ) / 1000. ) );

		// At this point the runner is closed and its worker released. The
		// output images are plain images: they were copied out of the
		// shared-memory blocks the Python worker returned, and remain valid
		// indefinitely.
	}

}
