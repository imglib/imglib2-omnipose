package net.imglib2.omnipose;

import java.io.IOException;

import org.apposed.appose.BuildException;
import org.apposed.appose.TaskException;
import org.junit.Assert;
import org.junit.Test;

import net.imglib2.omnipose.util.AxisInfo;
import net.imglib2.img.array.ArrayImgs;

/**
 * JUnit tests that check that the appose environment are correctly
 * installed/activated.
 */
public class EnvironmentTest
{

	@Test
	public void createEnvironment() throws BuildException, IOException, InterruptedException, TaskException
	{
		final OmniposeParameters params = OmniposeParameters.builder()
				.model( OmniposeBuiltinModels.BACT_PHASE_AFFINITY )
				.computeFlows( true )
				.channels( 0, 0 )
				.build();
		try (final OmniposeRunner runner = OmniposeRunner.create( BuildListeners.STD, TaskListeners.STD, params.torchVersion ))
		{
			runner.setInput( ArrayImgs.unsignedBytes( 128, 128 ), AxisInfo.XY );
			runner.run( params );
		}
		catch ( final BuildException | RuntimeException e )
		{
			e.printStackTrace();
			Assert.fail( "Got an exception when installing environment: " + e );
		}
	}
}
