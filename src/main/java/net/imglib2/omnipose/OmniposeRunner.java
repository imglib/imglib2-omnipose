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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import org.apache.commons.io.IOUtils;
import org.apposed.appose.Appose;
import org.apposed.appose.BuildException;
import org.apposed.appose.BuildListener;
import org.apposed.appose.LazyEnvironment;
import org.apposed.appose.NDArray;
import org.apposed.appose.ResidentWorker;
import org.apposed.appose.Service.Task;
import org.apposed.appose.Service.TaskStatus;
import org.apposed.appose.TaskEvent;
import org.apposed.appose.TaskException;

import net.imglib2.Dimensions;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.appose.DTypes;
import net.imglib2.appose.NDArrays;
import net.imglib2.appose.ShmImg;
import net.imglib2.omnipose.util.AxisInfo;
import net.imglib2.img.array.ArrayImg;
import net.imglib2.img.array.ArrayImgFactory;
import net.imglib2.type.NativeType;
import net.imglib2.type.numeric.IntegerType;
import net.imglib2.type.numeric.RealType;
import net.imglib2.type.numeric.integer.UnsignedByteType;
import net.imglib2.type.numeric.integer.UnsignedShortType;
import net.imglib2.util.ImgUtil;
import net.imglib2.util.Intervals;

/**
 * Runs Omnipose through Appose, exchanging images as shared-memory buffers.
 * <p>
 * The runner borrows a {@link ResidentWorker} from {@link SharedWorkerPool}
 * and holds the borrow as a {@link SharedWorkerPool.Lease}, which
 * {@link #close} releases: the worker process stays alive across
 * runs, so the Omnipose model loaded by the Python script is reused. The
 * underlying {@link LazyEnvironment} is shared by all runners of this JVM,
 * and built only once per environment; the worker process itself is shared by
 * all runners of this JVM, staying alive across runners until it sits idle
 * for a few minutes.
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
	 * Builds are serialized across runners thanks to {@link LazyEnvironment}.
	 */
	private static final String ENVIRONMENT_NAME = "omnipose-appose";

	/** The pool from which this runner borrows its worker process. */
	private static final SharedWorkerPool POOL = SharedWorkerPool.shared();

	/** The borrow of the shared worker process this runner holds. */
	private final SharedWorkerPool.Lease lease;

	private final ResidentWorker worker;

	/** Makes {@link #close} idempotent. */
	private final AtomicBoolean closed = new AtomicBoolean( false );

	private final Consumer< TaskEvent > taskListener;

	private String runScript;

	private boolean processed = false;

	private Task lastTask;

	private ShmImg< ? > inputImg;

	/**
	 * Whether {@link #inputImg} was allocated by this runner and must be closed
	 * with it. If false, the image was borrowed from the caller.
	 */
	private boolean inputOwned = false;

	private AxisInfo axisInfo;

	/**
	 * The dtype label for the output labels, as expected by the Python script
	 * (e.g. "uint16"), derived from the output type requested in setInput.
	 */
	private String labelDType;

	/**
	 * The last input image passed to {@link #setInput}, kept by reference so
	 * that we can detect passing the same image again and skip copying it into
	 * the shared-memory buffer.
	 */
	private Object inputSource;

	private OmniposeRunner( final SharedWorkerPool.Lease lease, final Consumer< TaskEvent > taskListener )
	{
		this.lease = lease;
		this.worker = lease.worker();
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
		worker.service();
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
	 * output. If the input is a {@link ShmImg}, it is used as is, without copy,
	 * and it will not be closed by this runner.
	 * <p>
	 * Optimization: if the same image instance is passed again after a previous
	 * call, it is assumed to be unchanged, and the copy to the shared-memory
	 * buffer is skipped. If you mutate an image between calls, pass a fresh
	 * copy or a new view instance instead.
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
	public < T extends RealType< T > & NativeType< T >, R extends IntegerType< R > & NativeType< R > > void setInput( final RandomAccessibleInterval< T > input, final AxisInfo axisInfo, final R outputType )
	{
		Objects.requireNonNull( input, "input" );
		Objects.requireNonNull( axisInfo, "axisInfo" );
		Objects.requireNonNull( outputType, "outputType" );

		this.axisInfo = axisInfo;
		this.labelDType = DTypes.dtype( outputType ).label();

		if ( input == inputSource )
		{
			// Same image as last time: the shared-memory buffer already
			// holds its pixels. Do not copy them again.
			processed = false;
			return;
		}
		inputSource = input;

		if ( input instanceof ShmImg< ? > )
		{
			// Already a shared-memory image: pass it as is, without copying.
			if ( inputOwned && inputImg != input )
				inputImg.close();
			inputImg = ( ShmImg< ? > ) input;
			inputOwned = false;
		}
		else
		{
			inputImg = ensureShm( inputImg, input );
			inputOwned = true;
		}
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

		if ( inputImg == null )
			throw new IllegalStateException( "The input image has not been set. Please execute setInput() first." );

		// Everything Omnipose but images.
		final Map< String, Object > map = new LinkedHashMap<>( params.toApposeMap( axisInfo ) );
		// The input image as its NDArray (shared in place), and the requested
		// labels pixel type.
		map.put( INPUT, inputImg.ndArray() );
		map.put( "output_dtype", labelDType );

		// Serialize runs on this worker, so that the model state stays
		// consistent.
		worker.exclusive().lock();
		try
		{
			final Task task = worker.task( runScript(), map );
			task.listen( taskListener );
			task.start();
			task.waitFor();

			if ( task.status != TaskStatus.COMPLETE )
				throw new TaskException( "Python task did not complete successfully: " + task.status
						+ ( task.error == null ? "" : ": " + task.error ), task );

			this.lastTask = task;
			processed = true;
		}
		finally
		{
			worker.exclusive().unlock();
		}
	}

	private String runScript() throws BuildException
	{
		if ( runScript == null )
		{
			try
			{
				runScript = IOUtils.toString( OmniposeRunner.class.getResource( "omnipose.py" ), StandardCharsets.UTF_8 );
			}
			catch ( final IOException e )
			{
				throw new BuildException( e );
			}
		}
		return runScript;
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
		final RandomAccessibleInterval< R > outputLabels = copyOut( LABELS );
		final RandomAccessibleInterval< UnsignedByteType > outputFlows = hasOutput( FLOWS ) ? copyOut( FLOWS ) : null;

		final AxisInfo axesLabels = axisInfo.removeChannelDim();
		final AxisInfo axesFlows = outputFlows == null
				? null
				: axesLabels.insertChannelDim( 2 );

		final Object count = lastTask.outputs.get( "n_objects" );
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
		final String envName = "omnipose-" + getTorchInstallSuffix( torchVersion );
		final String pixiToml = IOUtils.toString( OmniposeRunner.class.getResource( "pixi.toml" ), StandardCharsets.UTF_8 );
		final String utilScript = IOUtils.toString( OmniposeRunner.class.getResource( "omnipose_utils.py" ), StandardCharsets.UTF_8 );

		final LazyEnvironment environment = POOL.environment( envName, () -> new LazyEnvironment( ENVIRONMENT_NAME, Appose.pixi().content( pixiToml ), envName ) );

		final SharedWorkerPool.Lease lease = POOL.borrow( envName, environment, e -> e.python().init( utilScript ), buildListener );
		return new OmniposeRunner( lease, taskListener );
	}

	private boolean hasOutput( final String name )
	{
		return lastTask.outputs.get( name ) != null;
	}

	/**
	 * Copies the pixels of the named task output into a fresh plain image, then
	 * frees the shared-memory block that holds them. The block was created by
	 * the Python worker, and we are its last user.
	 */
	@SuppressWarnings( "unchecked" )
	private < R extends NativeType< R > > RandomAccessibleInterval< R > copyOut( final String name )
	{
		final Object output = lastTask.outputs.get( name );
		if ( !( output instanceof NDArray ) )
			throw new IllegalStateException( "The task did not return '" + name + "' as an image." );
		final NDArray nda = ( NDArray ) output;
		final ArrayImg< R, ? > source = ( ArrayImg< R, ? > ) NDArrays.asArrayImg( nda );
		final ArrayImg< R, ? > copy = new ArrayImgFactory<>( source.randomAccess().get() )
				.create( Intervals.dimensionsAsLongArray( source ) );
		ImgUtil.copy( source, copy );
		// The block is not used anymore: unlink it so the shared memory is
		// reclaimed even if the worker keeps a reference to it.
		nda.shm().unlinkOnClose( true );
		nda.close();
		return copy;
	}

	/**
	 * Returns an existing shared-memory buffer if its pixel type and dimensions
	 * match the input, copying the input into it; otherwise a new one with the
	 * input copied in. The buffer is owned by this runner: it is unlinked from
	 * shared memory when closed.
	 */
	@SuppressWarnings( "unchecked" )
	private static < T extends NativeType< T > > ShmImg< T > ensureShm( final ShmImg< ? > existing, final RandomAccessibleInterval< T > input )
	{
		if ( existing != null
				&& existing.getType().getClass().equals( input.randomAccess().get().getClass() )
				&& Intervals.equalDimensions( ( Dimensions ) existing, ( Dimensions ) input ) )
		{
			// Reuse the buffer, but we must refresh its content.
			ImgUtil.copy( input, ( ShmImg< T > ) existing );
			return ( ShmImg< T > ) existing;
		}

		if ( existing != null )
			existing.close();
		final ShmImg< T > shm = ShmImg.copyOf( input );
		// We own this block: closing it must reclaim the shared memory, even
		// though the worker process may still keep a mapping to it.
		shm.ndArray().shm().unlinkOnClose( true );
		return shm;
	}

	private void requireProcessed()
	{
		if ( !processed )
			throw new IllegalStateException( "The task has not been run yet. Please execute run() first." );
	}

	static String getTorchInstallSuffix( final String torchVersion )
	{
		if ( getOperatingSystem() == OperatingSystem.MACOS )
			return "cpu";

		if ( !hasCUDA() )
			return "cpu";

		return torchVersion;
	}

	public enum OperatingSystem
	{
		WINDOWS, LINUX, MACOS, UNKNOWN
	}

	private static OperatingSystem getOperatingSystem()
	{
		final String os = System.getProperty( "os.name" ).toLowerCase();

		if ( os.contains( "mac" ) || os.contains( "darwin" ) )
			return OperatingSystem.MACOS;

		if ( os.contains( "win" ) )
			return OperatingSystem.WINDOWS;

		if ( os.contains( "nux" ) || os.contains( "nix" ) || os.contains( "aix" ) )
			return OperatingSystem.LINUX;

		return OperatingSystem.UNKNOWN;
	}

	private static boolean hasCUDA()
	{
		if ( getOperatingSystem() == OperatingSystem.MACOS )
			return false;

		try
		{
			final ProcessBuilder pb = new ProcessBuilder( "nvidia-smi" );
			pb.redirectErrorStream( true );

			final Process process = pb.start();
			process.waitFor();

			return process.exitValue() == 0;
		}
		catch ( final IOException | InterruptedException e )
		{
			return false;
		}
	}

	/**
	 * Releases the borrow of the worker process, and closes the input buffer
	 * this runner allocated, if any (which unlinks it from shared memory; the
	 * worker process may keep a stale mapping to it, which is harmless). The
	 * environment stays built, and will be reused by other runners of this
	 * JVM; the worker process stays alive until its refcount reaches zero and
	 * it has been idle for a few minutes, then it is released.
	 */
	@Override
	public void close()
	{
		if ( !closed.compareAndSet( false, true ) )
			return;

		if ( inputOwned && inputImg != null )
		{
			inputImg.close();
			inputImg = null;
		}
		inputOwned = false;
		inputSource = null;

		lease.close();
	}
}
