package net.imglib2.omnipose;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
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
import net.imglib2.FinalDimensions;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.appose.ShmImg;
import net.imglib2.img.Img;
import net.imglib2.omnipose.util.AxisInfo;
import net.imglib2.type.NativeType;
import net.imglib2.type.numeric.IntegerType;
import net.imglib2.type.numeric.RealType;
import net.imglib2.type.numeric.integer.UnsignedByteType;
import net.imglib2.type.numeric.integer.UnsignedIntType;
import net.imglib2.type.numeric.integer.UnsignedLongType;
import net.imglib2.type.numeric.integer.UnsignedShortType;
import net.imglib2.util.ImgUtil;
import net.imglib2.util.Intervals;
import net.imglib2.util.Util;

/**
 * Runs Omnipose through Appose, exchanging images as shared-memory buffers.
 * <p>
 * The runner uses a {@link ResidentWorker}: the worker process stays alive
 * across runs, so the Omnipose model loaded by the Python script is reused.
 * The underlying {@link LazyEnvironment} is shared by all runners of this
 * JVM, and built only once per environment.
 * <p>
 * The input image is copied to a {@link ShmImg} buffer (or used as is if it
 * is already one), which is passed directly in the Appose task inputs; the
 * imglib2-appose {@code ImgLib2Codec} sends it as an NDArray without extra
 * copies. The Python worker returns its outputs as managed shared-memory
 * NDArrays, which this class wraps in {@link ShmImg}.
 */
public class OmniposeRunner implements AutoCloseable
{

	private static final String INPUT = "input";

	private static final String LABELS = "labels";

	private static final String FLOWS = "flows";

	/**
	 * Name of the pixi environment directory, shared by all the torch
	 * variants. Builds are serialized across runners thanks to
	 * {@link LazyEnvironment}.
	 */
	private static final String ENVIRONMENT_NAME = "omnipose-appose";

	/** Shared environments, keyed by the pixi sub-environment to activate. */
	private static final Map< String, LazyEnvironment > ENVIRONMENTS = new ConcurrentHashMap<>();

	/** Build listener writing to the standard streams. */
	private static final BuildListener STDOUT_BUILD_LISTENER = new BuildListener()
	{
		@Override
		public void buildOutput( final String envName, final String text )
		{
			System.out.println( text );
		}

		@Override
		public void buildError( final String envName, final String text )
		{
			System.err.println( text );
		}

		@Override
		public void buildProgress( final String envName, final String title, final long current, final long maximum )
		{
			if ( maximum > 0 )
				System.out.println( String.format( "%s - %s: %.1f%%", envName, title, 100. * current / maximum ) );
			else if ( title != null && !title.isEmpty() )
				System.out.println( envName + " - " + title );
		}
	};

	private final ResidentWorker worker;

	private final Consumer< TaskEvent > taskListener;

	private String runScript;

	private boolean processed = false;

	private Task lastTask;

	private ShmImg< ? > inputImg;

	/**
	 * Whether {@link #inputImg} was allocated by this runner and must be
	 * closed with it. If false, the image was borrowed from the caller.
	 */
	private boolean inputOwned = false;

	private AxisInfo axisInfo;

	private Dimensions labelDimensions;

	private NativeType< ? > labelType;

	private OmniposeRunner( final ResidentWorker worker, final Consumer< TaskEvent > taskListener )
	{
		this.worker = worker;
		this.taskListener = taskListener;
	}

	/**
	 * Initializes the runner: builds the Python environment if needed and
	 * starts the worker. Optional: {@link #run} starts the worker on first
	 * use anyway.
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
	 * output. If the input is a {@link ShmImg}, it is used as is, without
	 * copy, and it will not be closed by this runner.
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
		this.labelDimensions = outputLabelDimensions( input, axisInfo );
		this.labelType = outputType.copy();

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
	 * can be retrieved afterwards with {@link #getOutputLabels},
	 * {@link #getOutputFlows} or {@link #getOutput}.
	 *
	 * @param params
	 *            the parameters to run Omnipose with.
	 * @throws IllegalStateException
	 *             if {@link #setInput} has not been called.
	 * @throws BuildException
	 *             if the worker needs to be started and fails.
	 * @throws InterruptedException
	 *             if the thread is interrupted while waiting for the task.
	 * @throws RuntimeException
	 *             if the Python task fails.
	 */
	public void run( final OmniposeParameters params ) throws BuildException, InterruptedException, TaskException
	{
		Objects.requireNonNull( params, "params" );

		if ( inputImg == null )
			throw new IllegalStateException( "The input image has not been set. Please execute setInput() first." );

		// Everything Omnipose but images.
		final Map< String, Object > map = new LinkedHashMap<>( params.toApposeMap( axisInfo ) );
		// The input image, and the requested labels pixel type.
		map.put( INPUT, inputImg );
		map.put( "output_dtype", toPythonDType( labelType ) );

		// Serialize runs on this worker, so that the model state stays consistent.
		worker.exclusive().lock();
		try
		{
			final Task task = worker.task( runScript(), map );
			task.listen( taskListener );
			task.start();
			task.waitFor();

			if ( task.status != TaskStatus.COMPLETE )
				throw new RuntimeException( "Python script failed with error: " + task.error );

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
	 * Copies the labels output to the specified image.
	 *
	 * @param <R>
	 *            the pixel type of the output label image.
	 * @param outputLabels
	 *            the image to copy the labels to.
	 */
	public < R extends IntegerType< R > & NativeType< R > > void getOutputLabels( final RandomAccessibleInterval< R > outputLabels )
	{
		requireProcessed();
		try ( final ShmImg< ? > shm = outputShm( LABELS ) )
		{
			checkDims( LABELS, shm, outputLabels );
			copyShm( shm, outputLabels );
		}
		catch ( final Exception e )
		{
			throw new RuntimeException( e );
		}
	}

	/**
	 * Returns the labels output as a new image of the type specified in
	 * {@link #setInput(RandomAccessibleInterval, AxisInfo, IntegerType)}.
	 */
	public < R extends IntegerType< R > & NativeType< R > > Img< R > getOutputLabels()
	{
		requireProcessed();
		@SuppressWarnings( "unchecked" )
		final R type = ( R ) labelType.copy();
		final Img< R > outputLabels = Util
				.getArrayOrCellImgFactory( labelDimensions, type )
				.create( labelDimensions );

		getOutputLabels( outputLabels );
		return outputLabels;
	}

	/**
	 * Copies the flows output to the specified image.
	 *
	 * @param outputFlows
	 *            the image to copy the flows to.
	 * @throws IllegalStateException
	 *             if the flows were not computed.
	 */
	public void getOutputFlows( final RandomAccessibleInterval< UnsignedByteType > outputFlows )
	{
		requireProcessed();
		try ( final ShmImg< ? > shm = outputShm( FLOWS ) )
		{
			checkDims( FLOWS, shm, outputFlows );
			copyShm( shm, outputFlows );
		}
		catch ( final Exception e )
		{
			throw new RuntimeException( e );
		}
	}

	/**
	 * Returns the flows output as a new image.
	 *
	 * @throws IllegalStateException
	 *             if the flows were not computed.
	 */
	public Img< UnsignedByteType > getOutputFlows()
	{
		requireProcessed();
		try ( final ShmImg< ? > shm = outputShm( FLOWS ) )
		{
			final Img< UnsignedByteType > outputFlows = Util
					.getArrayOrCellImgFactory( shm, new UnsignedByteType() )
					.create( shm );
			copyShm( shm, outputFlows );
			return outputFlows;
		}
		catch ( final Exception e )
		{
			throw new RuntimeException( e );
		}
	}

	/**
	 * Returns an {@link OmniposeOutput} with the labels and, if computed, the
	 * flows.
	 * <p>
	 * The returned images wrap the managed shared-memory arrays returned by
	 * the Python task: no pixel data is copied. They remain valid as long as
	 * they are referenced, and the pixel type of the labels is the one
	 * specified in {@link #setInput(RandomAccessibleInterval, AxisInfo,
	 * IntegerType)}.
	 */
	public < R extends IntegerType< R > & NativeType< R > > OmniposeOutput< R > getOutput()
	{
		requireProcessed();
		final RandomAccessibleInterval< R > outputLabels = zeroCopy( LABELS );
		final RandomAccessibleInterval< UnsignedByteType > outputFlows =
				hasOutput( FLOWS ) ? zeroCopy( FLOWS ) : null;

		final AxisInfo axesLabels = axisInfo.removeChannelDim();
		final AxisInfo axesFlows = outputFlows == null
				? null
				: axesLabels.insertChannelDim( 2 );

		return new OmniposeOutput<>(
				outputLabels,
				axesLabels,
				outputFlows,
				axesFlows );
	}

	/**
	 * Creates a runner that selects the environment feature matching the
	 * current operating system and CUDA availability. Runners of this JVM
	 * share the underlying environment, which is built on first use.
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
	public static OmniposeRunner create( final Consumer< TaskEvent > taskListener, final String torchVersion ) throws IOException
	{
		final String envName = "omnipose-" + getTorchInstallSuffix( torchVersion );
		final String pixiToml = IOUtils.toString( OmniposeRunner.class.getResource( "pixi.toml" ), StandardCharsets.UTF_8 );
		final String utilScript = IOUtils.toString( OmniposeRunner.class.getResource( "omnipose_utils.py" ), StandardCharsets.UTF_8 );

		final LazyEnvironment environment = ENVIRONMENTS.computeIfAbsent( envName, name ->
		{
			final LazyEnvironment env = new LazyEnvironment( ENVIRONMENT_NAME, Appose.pixi().content( pixiToml ), name );
			env.addBuildListener( STDOUT_BUILD_LISTENER );
			return env;
		} );

		final ResidentWorker worker = new ResidentWorker( environment, e -> e.python().init( utilScript ) );
		return new OmniposeRunner( worker, taskListener );
	}

	private boolean hasOutput( final String name )
	{
		return lastTask.outputs.get( name ) != null;
	}

	private ShmImg< ? > outputShm( final String name )
	{
		final Object output = lastTask.outputs.get( name );
		if ( !( output instanceof NDArray ) )
			throw new IllegalStateException( "The task did not return '" + name + "' as an image." );
		return new ShmImg<>( ( NDArray ) output );
	}

	@SuppressWarnings( "unchecked" )
	private < R extends NativeType< R > > RandomAccessibleInterval< R > zeroCopy( final String name )
	{
		return ( RandomAccessibleInterval< R > ) outputShm( name );
	}

	/**
	 * Returns an existing shared-memory buffer if its pixel type and
	 * dimensions match the input, otherwise a new one; then copies the input
	 * into it.
	 */
	@SuppressWarnings( "unchecked" )
	private static < T extends NativeType< T > > ShmImg< T > ensureShm( final ShmImg< ? > existing, final RandomAccessibleInterval< T > input )
	{
		if ( existing != null
				&& existing.getType().getClass().equals( input.randomAccess().get().getClass() )
				&& Intervals.equalDimensions( ( Dimensions ) existing, ( Dimensions ) input ) )
			return ( ShmImg< T > ) existing;

		if ( existing != null )
			existing.close();
		return ShmImg.copyOf( input );
	}

	@SuppressWarnings( "unchecked" )
	private static < T extends NativeType< T > > void copyShm( final ShmImg< ? > source, final RandomAccessibleInterval< T > destination )
	{
		ImgUtil.copy( ( ShmImg< T > ) source, destination );
	}

	private static void checkDims( final String name, final ShmImg< ? > source, final RandomAccessibleInterval< ? > destination )
	{
		if ( !Intervals.equalDimensions( ( Dimensions ) source, ( Dimensions ) destination ) )
			throw new IllegalArgumentException(
					"Destination for '" + name + "' has dimensions "
							+ Intervals.toString( destination )
							+ " but Omnipose returned dimensions "
							+ Intervals.toString( source ) );
	}

	private void requireProcessed()
	{
		if ( !processed )
			throw new IllegalStateException( "The task has not been run yet. Please execute run() first." );
	}

	private static String toPythonDType( final NativeType< ? > type )
	{
		if ( type instanceof UnsignedByteType )
			return "uint8";
		if ( type instanceof UnsignedShortType )
			return "uint16";
		if ( type instanceof UnsignedIntType )
			return "uint32";
		if ( type instanceof UnsignedLongType )
			return "uint64";
		return "uint16";
	}

	private static Dimensions outputLabelDimensions( final Dimensions input, final AxisInfo axisInfo )
	{
		final long[] dims = input.dimensionsAsLongArray();

		if ( axisInfo.C() < 0 )
			return new FinalDimensions( dims );

		final long[] result = new long[ dims.length - 1 ];

		int j = 0;
		for ( int d = 0; d < dims.length; d++ )
			if ( d != axisInfo.C() )
				result[ j++ ] = dims[ d ];

		return new FinalDimensions( result );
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
	 * Releases the worker process of this runner. The environment stays
	 * built, and will be reused by other runners of this JVM.
	 */
	@Override
	public void close()
	{
		if ( inputOwned && inputImg != null )
		{
			inputImg.close();
			inputImg = null;
		}
		inputOwned = false;
		worker.close();
	}
}
