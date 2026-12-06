package net.imglib2.omnipose;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import org.apache.commons.io.IOUtils;
import org.apposed.appose.Appose;
import org.apposed.appose.BuildException;
import org.apposed.appose.Environment;
import org.apposed.appose.Service;
import org.apposed.appose.Service.Task;
import org.apposed.appose.Service.TaskStatus;
import org.apposed.appose.TaskException;

import net.imglib2.Dimensions;
import net.imglib2.FinalDimensions;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.appose.ShmImg;
import net.imglib2.img.Img;
import net.imglib2.omnipose.util.ApposeTaskListener;
import net.imglib2.omnipose.util.AxisInfo;
import net.imglib2.type.NativeType;
import net.imglib2.type.numeric.IntegerType;
import net.imglib2.type.numeric.RealType;
import net.imglib2.type.numeric.integer.UnsignedByteType;
import net.imglib2.type.numeric.integer.UnsignedShortType;
import net.imglib2.util.ImgUtil;
import net.imglib2.util.Intervals;
import net.imglib2.util.Util;

/**
 * Runs Omnipose through Appose, exchanging images as shared-memory buffers.
 * <p>
 * Input, labels and flows images are {@link ShmImg} buffers backed by named
 * shared-memory blocks. They are passed directly in the Appose task inputs,
 * from where the imglib2-appose {@code ImgLib2Codec} sends them as NDArrays
 * without extra copies.
 */
public class OmniposeRunner implements AutoCloseable
{

	private static final String INPUT = "input";

	private static final String LABELS = "output_labels";

	private static final String FLOWS = "output_flows";

	private final ApposeTaskListener listener;

	private final String envName;

	private Service service;

	private String runScript;

	private boolean processed = false;

	private ShmImg< ? > inputImg;

	private ShmImg< ? > labelsImg;

	private ShmImg< ? > flowsImg;

	private AxisInfo axisInfo;

	private Dimensions inputDimensions;

	private Dimensions labelDimensions;

	private Dimensions flowDimensions;

	private NativeType< ? > labelType;

	private OmniposeRunner( final String envName, final ApposeTaskListener listener )
	{
		this.envName = envName;
		this.listener = listener;
	}

	/**
	 * Initializes the runner: builds or reuses the Python environment, opens
	 * the worker, and loads the scripts. Must be called before
	 * {@link #setInput} and {@link #run}.
	 *
	 * @throws IOException
	 *             if reading the scripts or environment specification fails.
	 * @throws BuildException
	 *             if installing and building the Python environment fails.
	 * @throws InterruptedException
	 *             if the thread is interrupted while the environment builds.
	 * @throws TaskException
	 *             if the init task fails.
	 */
	public void init() throws IOException, BuildException, InterruptedException, TaskException
	{
		if ( service != null )
			throw new IllegalStateException( "init() must be called only once." );

		final String pixiToml = IOUtils.toString( OmniposeRunner.class.getResource( "pixi.toml" ), StandardCharsets.UTF_8 );
		final String utilScript = IOUtils.toString( OmniposeRunner.class.getResource( "omnipose_utils.py" ), StandardCharsets.UTF_8 );
		this.runScript = IOUtils.toString( OmniposeRunner.class.getResource( "omnipose.py" ), StandardCharsets.UTF_8 );

		final Environment env = Appose
				.pixi()
				.content( pixiToml )
				.subscribeProgress( listener.progressListener() )
				.subscribeOutput( listener.outputListener() )
				.subscribeError( listener.errorListener() )
				.build();
		this.service = env.activate( envName ).python().init( utilScript );
	}

	/**
	 * Sets the input image and prepares the labels output buffer. Same as
	 * {@link #setInput(RandomAccessibleInterval, AxisInfo, IntegerType)} with
	 * {@link UnsignedShortType} output labels.
	 */
	public < T extends RealType< T > & NativeType< T > > void setInput( final RandomAccessibleInterval< T > input, final AxisInfo axisInfo )
	{
		setInput( input, axisInfo, new UnsignedShortType() );
	}

	/**
	 * Sets the input image, copies it to a shared-memory buffer, and prepares
	 * the labels output buffer of the specified type.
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
		this.inputDimensions = new FinalDimensions( input );
		this.labelDimensions = outputLabelDimensions( input, axisInfo );
		this.labelType = outputType.copy();

		inputImg = ensureShm( inputImg, input );
		labelsImg = ensureShm( labelsImg, outputType.copy(), labelDimensions );
		processed = false;
	}

	/**
	 * Runs Omnipose on the input image set by {@link #setInput}.
	 *
	 * @param params
	 *            the parameters to run Omnipose with.
	 * @throws IllegalStateException
	 *             if {@link #setInput} has not been called.
	 * @throws InterruptedException
	 *             if the thread is interrupted while waiting for the task.
	 * @throws RuntimeException
	 *             if the Python task fails.
	 */
	public void run( final OmniposeParameters params ) throws InterruptedException, TaskException
	{
		Objects.requireNonNull( params, "params" );

		if ( inputImg == null )
			throw new IllegalStateException( "The input image has not been set. Please execute setInput() first." );

		if ( params.computeFlows )
		{
			flowDimensions = outputFlowDimensions( inputDimensions, axisInfo );
			flowsImg = ensureShm( flowsImg, new UnsignedByteType(), flowDimensions );
		}
		else
		{
			if ( flowsImg != null )
			{
				flowsImg.close();
				flowsImg = null;
			}
			flowDimensions = null;
		}

		// Everything Omnipose but images.
		final Map< String, Object > map = new LinkedHashMap<>( params.toApposeMap( axisInfo ) );
		// The input / output images.
		map.put( INPUT, inputImg );
		map.put( LABELS, labelsImg );
		map.put( FLOWS, flowsImg );

		runTask( map );
	}

	private void runTask( final Map< String, Object > map ) throws InterruptedException, TaskException
	{
		final Task task = service.task( runScript, map );
		task.listen( listener.taskListener() );
		task.start();
		task.waitFor();

		if ( task.status != TaskStatus.COMPLETE )
			throw new RuntimeException( "Python script failed with error: " + task.error );

		processed = true;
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
		checkMatch( LABELS, labelsImg, outputLabels );
		copyShm( labelsImg, outputLabels );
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
		if ( flowsImg == null )
			throw new IllegalStateException( "Output flows were not computed." );
		checkMatch( FLOWS, flowsImg, outputFlows );
		copyShm( flowsImg, outputFlows );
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
		if ( flowsImg == null )
			throw new IllegalStateException( "Output flows were not computed." );

		final Img< UnsignedByteType > outputFlows = Util
				.getArrayOrCellImgFactory( flowDimensions, new UnsignedByteType() )
				.create( flowDimensions );

		getOutputFlows( outputFlows );
		return outputFlows;
	}

	/**
	 * Returns an {@link OmniposeOutput} with the labels and, if computed, the
	 * flows.
	 */
	public < R extends IntegerType< R > & NativeType< R > > OmniposeOutput< R > getOutput()
	{
		final Img< R > outputLabels = getOutputLabels();
		final Img< UnsignedByteType > outputFlows = flowsImg == null
				? null
				: getOutputFlows();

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
	 * current operating system and CUDA availability.
	 *
	 * @param listener
	 *            the listener receiving progress and messages.
	 * @param torchVersion
	 *            the CUDA feature to use on GPU-capable machines, e.g. "cu126".
	 * @return a new runner.
	 */
	public static OmniposeRunner create( final ApposeTaskListener listener, final String torchVersion )
	{
		final String envName = "omnipose-" + getTorchInstallSuffix( torchVersion );
		return new OmniposeRunner( envName, listener );
	}

	/**
	 * Returns an existing shared-memory buffer if its pixel type and
	 * dimensions match the source, otherwise a new one; then copies the source
	 * into it.
	 */
	private static < T extends NativeType< T > > ShmImg< T > ensureShm( final ShmImg< ? > existing, final RandomAccessibleInterval< T > input )
	{
		final ShmImg< T > shm = ensureShm( existing, input.randomAccess().get().copy(), input );
		ImgUtil.copy( input, shm );
		return shm;
	}

	@SuppressWarnings( "unchecked" )
	private static < T extends NativeType< T > > ShmImg< T > ensureShm( final ShmImg< ? > existing, final T type, final Dimensions dimensions )
	{
		if ( existing != null
				&& existing.getType().getClass().equals( type.getClass() )
				&& Intervals.equalDimensions( existing, dimensions ) )
			return ( ShmImg< T > ) existing;

		if ( existing != null )
			existing.close();
		return new ShmImg<>( type.copy(), toInts( dimensions ) );
	}

	@SuppressWarnings( "unchecked" )
	private static < T extends NativeType< T > > void copyShm( final ShmImg< ? > source, final RandomAccessibleInterval< T > destination )
	{
		ImgUtil.copy( ( ShmImg< T > ) source, destination );
	}

	private static void checkMatch( final String name, final ShmImg< ? > source, final RandomAccessibleInterval< ? > destination )
	{
		if ( !Intervals.equalDimensions( source, destination ) )
			throw new IllegalArgumentException(
					"Destination for '" + name + "' has dimensions "
							+ Intervals.toString( destination )
							+ " but buffer has dimensions "
							+ Intervals.toString( source ) );

		final String sourceType = source.getType().getClass().getSimpleName();
		final String destinationType = destination.randomAccess().get().getClass().getSimpleName();
		if ( !sourceType.equals( destinationType ) )
			throw new IllegalArgumentException(
					"Destination for '" + name + "' has type "
							+ destinationType
							+ " but buffer has type "
							+ sourceType );
	}

	private void requireProcessed()
	{
		if ( !processed )
			throw new IllegalStateException( "The task has not been run yet. Please execute run() first." );
	}

	private static int[] toInts( final Dimensions dimensions )
	{
		final long[] dims = dimensions.dimensionsAsLongArray();
		final int[] result = new int[ dims.length ];
		for ( int d = 0; d < dims.length; d++ )
			result[ d ] = Math.toIntExact( dims[ d ] );
		return result;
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

	private static Dimensions outputFlowDimensions( final Dimensions input, final AxisInfo axisInfo )
	{
		final long[] dims = input.dimensionsAsLongArray();

		if ( axisInfo.C() < 0 )
		{
			final long[] result = new long[ dims.length + 1 ];

			result[ 0 ] = dims[ 0 ];
			result[ 1 ] = dims[ 1 ];
			result[ 2 ] = 3;

			for ( int d = 2; d < dims.length; d++ )
				result[ d + 1 ] = dims[ d ];

			return new FinalDimensions( result );
		}

		final long[] result = dims.clone();
		result[ axisInfo.C() ] = 3;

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

	@Override
	public void close()
	{
		if ( service != null )
		{
			try
			{
				service.close();
			}
			finally
			{
				service = null;
			}
		}
		if ( inputImg != null )
		{
			inputImg.close();
			inputImg = null;
		}
		if ( labelsImg != null )
		{
			labelsImg.close();
			labelsImg = null;
		}
		if ( flowsImg != null )
		{
			flowsImg.close();
			flowsImg = null;
		}
	}
}
