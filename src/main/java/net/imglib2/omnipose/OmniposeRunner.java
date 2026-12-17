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
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

import org.apache.commons.io.IOUtils;
import org.apposed.appose.BuildException;
import org.apposed.appose.BuildListener;
import org.apposed.appose.TaskEvent;
import org.apposed.appose.TaskException;

import net.imglib2.RandomAccessibleInterval;
import net.imglib2.appose.DTypes;
import net.imglib2.appose.ShmImg;
import net.imglib2.appose.utils.AxisInfo;
import net.imglib2.appose.utils.ResidentTool;
import net.imglib2.appose.utils.ToolSpec;
import net.imglib2.appose.utils.Utils;
import net.imglib2.type.NativeType;
import net.imglib2.type.numeric.IntegerType;
import net.imglib2.type.numeric.RealType;
import net.imglib2.type.numeric.integer.UnsignedByteType;
import net.imglib2.type.numeric.integer.UnsignedShortType;

/**
 * Runs Omnipose through Appose, exchanging images as shared-memory buffers.
 * <p>
 * The runner delegates to a {@link ResidentTool}: the Omnipose Python
 * environment is built on first use and shared by all the runners of this
 * JVM, and the worker process stays alive across runners until it sits idle
 * for a few minutes, so that the model loaded by the Python script is reused.
 * <p>
 * The input image is copied to a {@link ShmImg} buffer (or used as is if it is
 * already one), whose underlying NDArray is passed directly in the Appose task
 * inputs, without extra copies. The Python worker returns its outputs as named
 * shared-memory NDArrays; {@link #getOutput} copies their pixels into plain
 * images and frees the shared-memory blocks right after. Only the input
 * buffer, which this runner reuses across runs, stays in shared memory.
 */
public class OmniposeRunner implements AutoCloseable
{

	private static final String INPUT = "input";

	private static final String LABELS = "labels";

	private static final String FLOWS = "flows";

	/**
	 * Name of the pixi environment directory, shared by all the torch variants.
	 * Builds are serialized across runners thanks to {@link org.apposed.appose.LazyEnvironment}.
	 */
	private static final String ENVIRONMENT_NAME = "omnipose-appose";

	/** The resident tool this runner delegates to. */
	private final ResidentTool tool;

	private final Consumer< TaskEvent > taskListener;

	private boolean processed = false;

	private AxisInfo axisInfo;

	/**
	 * The dtype label for the output labels, as expected by the Python script
	 * (e.g. "uint16"), derived from the output type requested in setInput.
	 */
	private String labelDType;

	private OmniposeRunner( final ResidentTool tool, final Consumer< TaskEvent > taskListener )
	{
		this.tool = tool;
		this.taskListener = taskListener;
	}

	/**
	 * Initializes the runner: builds the Python environment if needed and
	 * starts the worker. Optional: {@link #run} starts the worker on first use
	 * anyway.
	 *
	 * @throws BuildException
	 *             if installing and building the Python environment fails.
	 */
	public void init() throws BuildException
	{
		tool.init();
	}

	/**
	 * Sets the input image. Same as
	 * {@link #setInput(RandomAccessibleInterval, AxisInfo, IntegerType)} with
	 * {@link UnsignedShortType} output labels.
	 */
	public < T extends RealType< T > & NativeType< T > > void setInput( final RandomAccessibleInterval< T > input, final AxisInfo axisInfo )
	{
		setInput( input, axisInfo, new UnsignedShortType() );
	}

	/**
	 * Sets the input image, and records the desired pixel type for the labels
	 * output. The input is passed to the {@link ResidentTool}, which copies it
	 * to a shared-memory buffer, reused across runs.
	 *
	 * @param <T>
	 *            the pixel type of the input image.
	 * @param <R>
	 *            the pixel type of the output label image.
	 * @param input
	 *            the input image.
	 * @param axisInfo
	 *            the AxisInfo of the input image.
	 * @param outputType
	 *            the desired pixel type for the output labels image.
	 */
	public < T extends RealType< T > & NativeType< T >, R extends IntegerType< R > & NativeType< R > > void setInput(
			final RandomAccessibleInterval< T > input, final AxisInfo axisInfo, final R outputType )
	{
		Objects.requireNonNull( input, "input" );
		Objects.requireNonNull( axisInfo, "axisInfo" );
		Objects.requireNonNull( outputType, "outputType" );

		this.axisInfo = axisInfo;
		this.labelDType = DTypes.dtype( outputType ).label();
		tool.setInput( input );
		processed = false;
	}

	/**
	 * Runs Omnipose on the input image set by {@link #setInput}. The outputs
	 * can be retrieved afterwards with {@link #getOutput}.
	 *
	 * @param params
	 *            the parameters to run Omnipose with.
	 * @throws IllegalStateException
	 *             if {@link #setInput} has not been called.
	 * @throws BuildException
	 *             if the worker needs to be started and fails.
	 * @throws InterruptedException
	 *             if the thread is interrupted while waiting for the task.
	 * @throws TaskException
	 *             if the Python task fails.
	 */
	public void run( final OmniposeParameters params ) throws BuildException, InterruptedException, TaskException
	{
		Objects.requireNonNull( params, "params" );

		if ( !tool.hasInput() )
			throw new IllegalStateException( "The input image has not been set. Please execute setInput() first." );

		// Everything Omnipose but images.
		final Map< String, Object > map = new LinkedHashMap<>( params.toApposeMap( axisInfo ) );
		// The input image as its NDArray (shared in place), and the requested
		// labels pixel type.
		map.put( INPUT, tool.inputNDArray() );
		map.put( "output_dtype", labelDType );

		tool.run( map, taskListener );
		processed = true;
	}

	/**
	 * Returns an {@link OmniposeOutput} with the labels and, if computed, the
	 * flows.
	 * <p>
	 * The pixel data is copied out of the shared-memory blocks returned by the
	 * Python task, which are freed right after: the returned images are plain
	 * images, valid indefinitely. The pixel type of the labels is the one
	 * specified in
	 * {@link #setInput(RandomAccessibleInterval, AxisInfo, IntegerType)}.
	 * <p>
	 * This method must be called only once per {@link #run}: the shared-memory
	 * blocks holding the task outputs do not survive it.
	 */
	public < R extends IntegerType< R > & NativeType< R > > OmniposeOutput< R > getOutput()
	{
		requireProcessed();
		final RandomAccessibleInterval< R > outputLabels = tool.takeOutput( LABELS );
		final RandomAccessibleInterval< UnsignedByteType > outputFlows = tool.hasOutput( FLOWS )
				? tool.takeOutput( FLOWS )
				: null;

		final AxisInfo axesLabels = axisInfo.removeChannelDim();
		final AxisInfo axesFlows = outputFlows == null
				? null
				: axesLabels.insertChannelDim( 2 );

		final Object count = tool.outputs().get( "n_objects" );
		final long nObjects = count instanceof Number ? ( ( Number ) count ).longValue() : -1;

		return new OmniposeOutput<>(
				outputLabels,
				axesLabels,
				outputFlows,
				axesFlows,
				nObjects );
	}

	/**
	 * Creates a runner that selects the environment feature matching the
	 * current operating system and CUDA availability. Runners of this JVM share
	 * the underlying environment, which is built on first use, and the worker
	 * process: it is started on first use and released when it has had no
	 * borrower for a few minutes.
	 *
	 * @param taskListener
	 *            the listener receiving the events of each task run by this
	 *            runner.
	 * @param torchVersion
	 *            the CUDA feature to use on GPU-capable machines, e.g. "cu126".
	 * @return a new runner.
	 * @throws IOException
	 *             if reading the environment specification or scripts fails.
	 */
	public static OmniposeRunner create(
			final BuildListener buildListener,
			final Consumer< TaskEvent > taskListener,
			final String torchVersion ) throws IOException
	{
		final String envName = "omnipose-" + Utils.getTorchInstallSuffix( torchVersion );
		final ToolSpec spec = ToolSpec.pixi(
				envName,
				ENVIRONMENT_NAME,
				IOUtils.toString( OmniposeRunner.class.getResource( "pixi.toml" ), StandardCharsets.UTF_8 ),
				IOUtils.toString( OmniposeRunner.class.getResource( "omnipose_utils.py" ), StandardCharsets.UTF_8 ),
				IOUtils.toString( OmniposeRunner.class.getResource( "omnipose.py" ), StandardCharsets.UTF_8 ) );
		return new OmniposeRunner( ResidentTool.open( spec, buildListener ), taskListener );
	}

	private void requireProcessed()
	{
		if ( !processed )
			throw new IllegalStateException( "The task has not been run yet. Please execute run() first." );
	}

	/**
	 * Releases the borrow of the worker process, and closes the input buffer
	 * allocated for this runner.
	 */
	@Override
	public void close()
	{
		tool.close();
	}
}
