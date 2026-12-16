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
import java.util.function.Consumer;

import javax.swing.ImageIcon;

import org.apposed.appose.BuildException;
import org.apposed.appose.BuildListener;
import org.apposed.appose.TaskEvent;
import org.apposed.appose.TaskException;

import net.imglib2.RandomAccessibleInterval;
import net.imglib2.omnipose.util.AxisInfo;
import net.imglib2.type.NativeType;
import net.imglib2.type.numeric.IntegerType;
import net.imglib2.type.numeric.RealType;
import net.imglib2.type.numeric.integer.UnsignedShortType;

public class Omnipose
{

	/**
	 * Run Omnipose with the given parameters on the given image, and return the
	 * resulting label image, and optionally the flows.
	 *
	 * @param <T>
	 *            the pixel type of the input image.
	 * @param <R>
	 *            the pixel type of the output label image. It can be either
	 *            UnsignedShortType or UnsignedIntType (if the number of labels
	 *            in one image is larger than 65k).
	 * @param img
	 *            the input image. X and Y axes must be at positions 0 and 1
	 *            respectively. If not, a {@link IllegalArgumentException} is
	 *            thrown.
	 * @param axisInfo
	 *            the AxisInfo of the input image.
	 * @param outputType
	 *            the desired pixel type for the output labels image. It can be
	 *            either UnsignedShortType or UnsignedIntType (if the number of
	 *            labels in one image is larger than 65k).
	 * @param params
	 *            the parameters to run Omnipose with.
	 * @param buildListener
	 *            the listener to receive environment build events.
	 * @param listener
	 *            the consumer receiving the events of each task run by this
	 *            call.
	 *
	 * @return a {@link OmniposeOutput} object containing the label image, and
	 *         optionally the flows image.
	 *
	 * @throws BuildException
	 *             if installing and building the Python environment fails.
	 * @throws IOException
	 *             if reading the Python scripts or environment specifications
	 *             fails.
	 * @throws InterruptedException
	 *             if the Python process is interrupted while running.
	 * @throws TaskException
	 *             if executing the Python script fails.
	 */
	public static < T extends RealType< T > & NativeType< T >, R extends IntegerType< R > & NativeType< R > > OmniposeOutput< R > omnipose(
			final RandomAccessibleInterval< T > img,
			final AxisInfo axisInfo,
			final R outputType,
			final OmniposeParameters params,
			final BuildListener buildListener,
			final Consumer< TaskEvent > listener ) throws BuildException, IOException, InterruptedException, TaskException
	{
		return run( img, axisInfo, outputType, params, buildListener, listener );
	}

	public static < T extends RealType< T > & NativeType< T > > OmniposeOutput< UnsignedShortType > omnipose(
			final RandomAccessibleInterval< T > img,
			final AxisInfo axisInfo,
			final OmniposeParameters params,
			final BuildListener buildListener,
			final Consumer< TaskEvent > listener ) throws BuildException, IOException, InterruptedException, TaskException
	{
		return omnipose( img, axisInfo, new UnsignedShortType(), params, buildListener, listener );
	}

	/**
	 * Core method to run Omnipose. To be used by other methods in this class.
	 *
	 * @param <T>
	 *            the pixel type of the input image.
	 * @param img
	 *            the input image. X and Y axes must be at positions 0 and 1
	 *            respectively.
	 * @param axisInfo
	 *            the AxisInfo of the input image.
	 * @param params
	 *            the parameters to run Omnipose with.
	 * @return an {@link OmniposeOutput} containing the label image, and
	 *         optionally the flows image. If flows are not computed, the output
	 *         will contain only the label image.
	 */
	private static < T extends RealType< T > & NativeType< T >, R extends IntegerType< R > & NativeType< R > > OmniposeOutput< R > run(
			final RandomAccessibleInterval< T > input,
			final AxisInfo axisInfo,
			final R outputType,
			final OmniposeParameters params,
			final BuildListener buildListener,
			final Consumer< TaskEvent > listener ) throws BuildException, IOException, InterruptedException, TaskException
	{
		if ( axisInfo.x() != 0 || axisInfo.y() != 1 )
			throw new IllegalArgumentException( "X and Y axes must be at positions 0 and 1 respectively." );

		// Do we have a 5D image? If yes we process time-point by time-point.
		final long nt = axisInfo.nTimePoints( input );
		final long nz = axisInfo.nZ( input );

		try (OmniposeRunner runner = OmniposeRunner.create( buildListener, listener, params.torchVersion ))
		{
			runner.init();
			if ( nt > 1 && nz > 1 )
			{
				final OmniposeRunnerWrapper wrapper = new OmniposeRunnerWrapper( runner, d -> {} );
				return wrapper.run( input, axisInfo, outputType, params );
			}
			else
			{
				// Otherwise process in one go.
				runner.setInput( input, axisInfo, outputType );
				runner.run( params );
				return runner.getOutput();
			}
		}
	}

	public static final ImageIcon omniposeLogo()
	{
		return new ImageIcon( Omnipose.class.getResource( "/images/omniposelogo.png" ) );
	}

	public static final ImageIcon omniposeLogo64()
	{
		return new ImageIcon( Omnipose.class.getResource( "/images/omniposelogo-64x.png" ) );
	}

	private Omnipose()
	{}
}
