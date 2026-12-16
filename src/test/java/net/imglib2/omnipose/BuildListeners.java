package net.imglib2.omnipose;

import org.apposed.appose.BuildListener;

/**
 * A standard build listener for the tests, in place of the
 * {@code BuildListener.STD} convenience of the appose chunky branch, which the
 * released 0.13.0 does not ship.
 */
public class BuildListeners
{

	public static final BuildListener STD = new BuildListener()
	{

		@Override
		public void buildStarted( final String envName )
		{
			System.out.println( "[" + envName + "] Build started" );
		}

		@Override
		public void buildProgress( final String envName, final String title, final long current, final long maximum )
		{
			System.out.println( "[" + envName + "] " + title + " (" + current + "/" + maximum + ")" );
		}

		@Override
		public void buildOutput( final String envName, final String text )
		{
			System.out.println( "[" + envName + "] " + text );
		}

		@Override
		public void buildError( final String envName, final String text )
		{
			if ( text != null && text.contains( "The" ) && text.contains( "environment has been installed." ) )
			{
				buildOutput( envName, "Environment is ready." );
				return;
			}
			System.err.println( "[" + envName + "] ERROR: " + text );
		}

		@Override
		public void buildFinished( final String envName, final Throwable error )
		{
			if ( error == null )
				System.out.println( "[" + envName + "] Build finished" );
			else
			{
				System.err.println( "[" + envName + "] Build finished with error: " + error.getMessage() );
				error.printStackTrace();
			}
		}
	};

	private BuildListeners()
	{}
}
