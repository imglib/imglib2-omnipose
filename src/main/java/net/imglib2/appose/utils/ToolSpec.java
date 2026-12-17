package net.imglib2.appose.utils;

import java.util.Objects;
import java.util.function.Supplier;

import org.apposed.appose.Appose;
import org.apposed.appose.Builder;

/**
 * The immutable description of a Python tool, installed via pixi and run in a
 * resident worker by a {@link ResidentTool}.
 * <p>
 * A tool is specified by: an environment builder, e.g. pixi given as the
 * content of a {@code pixi.toml} file (see the {@link #pixi} factory); an init
 * script, run once when the worker process starts; and a run script, run for
 * each job. The spec also carries two names: the <em>logical</em> name, which
 * keys the worker in the {@link SharedWorkerPool} (so two specs with the same
 * name share one warm worker), and the environment <em>directory</em> name,
 * shared by all the variants of an environment (so that pixi does not rebuild
 * the same directory for each variant).
 * <p>
 * Close to Curtis and Brian's skiop? But limited to imglib2 scope.
 */
public final class ToolSpec
{

	private final String name;

	private final String envDirName;

	private final Supplier< Builder< ? > > envBuilder;

	private final String initScript;

	private final String runScript;

	/**
	 * Creates a new tool spec, with a pixi-specified environment.
	 *
	 * @param name
	 *            the logical name of the tool, keying its worker in the
	 *            {@link SharedWorkerPool}.
	 * @param envDirName
	 *            the name of the environment directory on disk, shared across
	 *            the variants of the tool.
	 * @param pixiToml
	 *            the content of the {@code pixi.toml} file specifying the
	 *            environment.
	 * @param initScript
	 *            the Python script run once when the worker process starts.
	 * @param runScript
	 *            the Python script run for each job.
	 */
	public static ToolSpec pixi(
			final String name,
			final String envDirName,
			final String pixiToml,
			final String initScript,
			final String runScript )
	{
		return new ToolSpec( name, envDirName, () -> Appose.pixi().content( pixiToml ), initScript, runScript );
	}

	/**
	 * Creates a new tool spec, with an environment built by the given builder
	 * supplier, e.g. {@code () -> Appose.mamba().content( yaml )}.
	 *
	 * @param name
	 *            the logical name of the tool, keying its worker in the
	 *            {@link SharedWorkerPool}.
	 * @param envDirName
	 *            the name of the environment directory on disk, shared across
	 *            the variants of the tool.
	 * @param envBuilder
	 *            the supplier of the environment builder.
	 * @param initScript
	 *            the Python script run once when the worker process starts.
	 * @param runScript
	 *            the Python script run for each job.
	 */
	public ToolSpec(
			final String name,
			final String envDirName,
			final Supplier< Builder< ? > > envBuilder,
			final String initScript,
			final String runScript )
	{
		this.name = Objects.requireNonNull( name, "name" );
		this.envDirName = Objects.requireNonNull( envDirName, "envDirName" );
		this.envBuilder = Objects.requireNonNull( envBuilder, "envBuilder" );
		this.initScript = Objects.requireNonNull( initScript, "initScript" );
		this.runScript = Objects.requireNonNull( runScript, "runScript" );
	}

	/** The logical name of the tool, keying its worker in the pool. */
	public String name()
	{
		return name;
	}

	/** The name of the environment directory, shared across tool variants. */
	public String envDirName()
	{
		return envDirName;
	}

	/** The supplier of the environment builder. */
	public Supplier< Builder< ? > > envBuilder()
	{
		return envBuilder;
	}

	/** The Python script run once when the worker process starts. */
	public String initScript()
	{
		return initScript;
	}

	/** The Python script run for each job. */
	public String runScript()
	{
		return runScript;
	}
}
