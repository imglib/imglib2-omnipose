package net.imglib2.appose.utils;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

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
import net.imglib2.appose.NDArrays;
import net.imglib2.appose.ShmImg;
import net.imglib2.img.array.ArrayImg;
import net.imglib2.img.array.ArrayImgFactory;
import net.imglib2.type.NativeType;
import net.imglib2.util.ImgUtil;
import net.imglib2.util.Intervals;

/**
 * A borrow of a warm worker process, running the tool described by a
 * {@link ToolSpec}.
 * <p>
 * Opening a resident tool borrows a worker from the {@link SharedWorkerPool}:
 * the environment it needs is built on first use and shared by all the tools
 * of this JVM with the same spec, and the worker process stays alive across
 * users until it has had no borrower for a few minutes. The tool state held by
 * the Python process (e.g. a loaded model) survives the runs; for this reason
 * {@link #run} serializes the jobs of the underlying worker.
 * <p>
 * The tool exchanges images as shared-memory buffers: {@link #setInput} copies
 * the input to a {@link ShmImg} buffer, which the caller puts in the task
 * inputs via {@link #inputNDArray}, and which is reused across runs; the
 * outputs are copied out of their shared-memory blocks by {@link #takeOutput},
 * which frees the blocks right after.
 *
 * @author Jean-Yves Tinevez
 */
public final class ResidentTool implements AutoCloseable
{

	private final SharedWorkerPool.Lease lease;

	private final ToolSpec spec;

	/** Makes {@link #close} idempotent. */
	private final AtomicBoolean closed = new AtomicBoolean( false );

	/**
	 * The last input image passed to {@link #setInput}, kept by reference so
	 * that we can detect passing the same image again and skip copying it into
	 * the shared-memory buffer.
	 */
	private Object inputSource;

	private ShmImg< ? > inputImg;

	/**
	 * Whether {@link #inputImg} was allocated by this tool and must be closed
	 * with it. If false, the image was borrowed from the caller.
	 */
	private boolean inputOwned = false;

	/** The outputs of the last run. */
	private Map< String, Object > lastOutputs;

	private ResidentTool( final SharedWorkerPool.Lease lease, final ToolSpec spec )
	{
		this.lease = lease;
		this.spec = spec;
	}

	/**
	 * Opens a resident tool with the given spec: builds the environment if
	 * needed and borrows a worker from the pool shared by all consumers of
	 * this JVM.
	 *
	 * @param spec
	 *            the description of the tool to run.
	 * @param buildListener
	 *            the listener receiving the events of a build this call may
	 *            trigger (may be null).
	 * @return a new resident tool.
	 */
	public static ResidentTool open( final ToolSpec spec, final BuildListener buildListener )
	{
		final SharedWorkerPool pool = SharedWorkerPool.shared();
		final LazyEnvironment environment = pool.environment( spec.name(),
				() -> new LazyEnvironment( spec.envDirName(), spec.envBuilder().get(), spec.name() ) );
		final SharedWorkerPool.Lease lease = pool.borrow( spec.name(), environment,
				e -> e.python().init( spec.initScript() ), buildListener );
		return new ResidentTool( lease, spec );
	}

	/**
	 * Warms up the tool: starts the worker process, running the init script.
	 * Optional: {@link #run} starts the worker on first use anyway.
	 *
	 * @throws BuildException
	 *             if installing and building the Python environment fails.
	 */
	public void init() throws BuildException
	{
		lease.worker().service();
	}

	/**
	 * Returns whether an input image has been set with {@link #setInput}.
	 */
	public boolean hasInput()
	{
		return inputImg != null;
	}

	/**
	 * Sets the input image, copying it to a shared-memory buffer that is
	 * reused across runs. If the input is a {@link ShmImg}, it is used as is,
	 * without copy, and it will not be closed by this tool.
	 * <p>
	 * Optimization: if the same image instance is passed again after a
	 * previous call, it is assumed to be unchanged, and the copy to the
	 * shared-memory buffer is skipped. If you mutate an image between calls,
	 * pass a fresh copy or a new view instance instead.
	 *
	 * @param <T>
	 *            the pixel type of the input image.
	 * @param input
	 *            the input image.
	 */
	public < T extends NativeType< T > > void setInput( final RandomAccessibleInterval< T > input )
	{
		Objects.requireNonNull( input, "input" );

		if ( input == inputSource )
		{
			// Same image as last time: the shared-memory buffer already holds
			// its pixels. Do not copy them again.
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
	}

	/**
	 * Returns the NDArray of the input buffer, to be put in the task inputs
	 * map by the caller.
	 *
	 * @throws IllegalStateException
	 *             if no input image has been set.
	 */
	public NDArray inputNDArray()
	{
		if ( inputImg == null )
			throw new IllegalStateException( "The input image has not been set. Please execute setInput() first." );
		return inputImg.ndArray();
	}

	/**
	 * Runs one job of the tool: the run script of its spec, with the given
	 * inputs. The jobs are serialized on the underlying worker, so that the
	 * state it holds stays consistent. The outputs of the run can be
	 * retrieved afterwards with {@link #takeOutput} and {@link #outputs}.
	 *
	 * @param inputs
	 *            the task inputs map.
	 * @param taskListener
	 *            the listener receiving the events of this task (may be null).
	 * @return the outputs of the task.
	 * @throws BuildException
	 *             if the worker needs to be started and fails.
	 * @throws InterruptedException
	 *             if the thread is interrupted while waiting for the task.
	 * @throws TaskException
	 *             if the Python task fails.
	 */
	public Map< String, Object > run(
			final Map< String, Object > inputs,
			final Consumer< TaskEvent > taskListener )
			throws BuildException, InterruptedException, TaskException
	{
		final ResidentWorker worker = lease.worker();

		worker.exclusive().lock();
		try
		{
			final Task task = worker.task( spec.runScript(), inputs );
			if ( taskListener != null )
				task.listen( taskListener );
			task.start();
			task.waitFor();

			if ( task.status != TaskStatus.COMPLETE )
				throw new TaskException( "Python task did not complete successfully: " + task.status + ( task.error == null ? "" : ": " + task.error ), task );

			this.lastOutputs = task.outputs;
			return task.outputs;
		}
		finally
		{
			worker.exclusive().unlock();
		}
	}

	/**
	 * Returns whether the last run returned an output of the given name.
	 *
	 * @throws IllegalStateException
	 *             if the tool has not run yet.
	 */
	public boolean hasOutput( final String name )
	{
		requireRan();
		return lastOutputs.get( name ) != null;
	}

	/**
	 * Returns the outputs of the last run, as a map from output name to
	 * output value. Note that the values that were taken with
	 * {@link #takeOutput} are not usable anymore, as their shared-memory
	 * blocks were freed.
	 *
	 * @throws IllegalStateException
	 *             if the tool has not run yet.
	 */
	public Map< String, Object > outputs()
	{
		requireRan();
		return lastOutputs;
	}

	/**
	 * Returns the named output of the last run as a plain image: its pixels
	 * are copied out of the shared-memory block that holds them, which is
	 * freed right after. The returned image is valid indefinitely.
	 * <p>
	 * This method must be called at most once per run and per output name:
	 * the shared-memory block holding the output does not survive it.
	 *
	 * @param <R>
	 *            the pixel type of the returned image.
	 * @param name
	 *            the name of the output in the task outputs.
	 * @return a new image with the pixels of the output.
	 * @throws IllegalStateException
	 *             if the tool has not run yet, or the output is not an image.
	 */
	@SuppressWarnings( "unchecked" )
	public < R extends NativeType< R > > ArrayImg< R, ? > takeOutput( final String name )
	{
		requireRan();
		final Object output = lastOutputs.get( name );
		if ( !( output instanceof NDArray ) )
			throw new IllegalStateException( "The tool did not return '" + name + "' as an image." );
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
	 * Releases the borrow of the worker process, and closes the input buffer
	 * this tool allocated, if any (which unlinks it from shared memory; the
	 * worker process may keep a stale mapping to it, which is harmless). The
	 * environment stays built, and will be reused by other tools of this JVM;
	 * the worker process stays alive until its refcount reaches zero and it
	 * has been idle for a few minutes, then it is released.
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

	private void requireRan()
	{
		if ( lastOutputs == null )
			throw new IllegalStateException( "The tool has not run yet. Please execute run() first." );
	}

	/**
	 * Returns an existing shared-memory buffer if its pixel type and dimensions
	 * match the input, copying the input into it; otherwise a new one with the
	 * input copied in. The buffer is owned by this tool: it is unlinked from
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
}
