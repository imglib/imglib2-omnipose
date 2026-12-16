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

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

import org.apposed.appose.BuildListener;
import org.apposed.appose.Environment;
import org.apposed.appose.LazyEnvironment;
import org.apposed.appose.ResidentWorker;
import org.apposed.appose.Service;

/**
 * Shares environments and resident workers.
 */
public class SharedWorkerPool
{

	private static final class SharedWorker
	{
		final ResidentWorker worker;

		int refs;

		ScheduledFuture< ? > idleTask;

		SharedWorker( final ResidentWorker worker )
		{
			this.worker = worker;
		}
	}

	/**
	 * A borrow of a shared worker, as returned by {@link #borrow}. Close it
	 * when done: the pool then decides whether the underlying process may
	 * actually be released, based on the refcount and the idle timeout, and
	 * unregisters the build listener that came with the borrow.
	 */
	public static final class Lease implements AutoCloseable
	{
		private final SharedWorkerPool pool;

		private final String name;

		private final ResidentWorker worker;

		private final BuildListener buildListener;

		Lease( final SharedWorkerPool pool, final String name, final ResidentWorker worker, final BuildListener buildListener )
		{
			this.pool = pool;
			this.name = name;
			this.worker = worker;
			this.buildListener = buildListener;
		}

		/** The borrowed worker. */
		public ResidentWorker worker()
		{
			return worker;
		}

		@Override
		public void close()
		{
			pool.release( name, worker, buildListener );
		}
	}

	private static final SharedWorkerPool SHARED = new SharedWorkerPool( 5 );

	private final long idleTimeoutMinutes;

	/** Evicter of the idle shared workers. */
	private final ScheduledExecutorService idleScheduler;

	/** Shared environments, keyed by their logical name. */
	private final Map< String, LazyEnvironment > environments = new ConcurrentHashMap<>();

	/**
	 * Fan-out build listeners, one per environment. The released
	 * {@link LazyEnvironment} cannot remove a build listener once registered,
	 * so the pool registers a single fan-out listener per environment, and
	 * registers and unregisters the individual borrowers' listeners in it.
	 */
	private final Map< String, BuildFanout > buildFanouts = new ConcurrentHashMap<>();

	/** Shared workers, keyed by their logical name. */
	private final Map< String, SharedWorker > workers = new ConcurrentHashMap<>();

	/** Forwards build events to a dynamic set of listeners. */
	private static final class BuildFanout implements BuildListener
	{

		final List< BuildListener > listeners = new CopyOnWriteArrayList<>();

		@Override
		public void buildStarted( final String envName )
		{
			listeners.forEach( l -> l.buildStarted( envName ) );
		}

		@Override
		public void buildProgress( final String envName, final String title, final long current, final long maximum )
		{
			listeners.forEach( l -> l.buildProgress( envName, title, current, maximum ) );
		}

		@Override
		public void buildOutput( final String envName, final String text )
		{
			listeners.forEach( l -> l.buildOutput( envName, text ) );
		}

		@Override
		public void buildError( final String envName, final String text )
		{
			listeners.forEach( l -> l.buildError( envName, text ) );
		}

		@Override
		public void buildFinished( final String envName, final Throwable error )
		{
			listeners.forEach( l -> l.buildFinished( envName, error ) );
		}
	}

	private SharedWorkerPool( final long idleTimeoutMinutes )
	{
		this.idleTimeoutMinutes = idleTimeoutMinutes;
		this.idleScheduler = Executors.newSingleThreadScheduledExecutor( r -> {
			final Thread thread = new Thread( r, "appose-worker-idle" );
			thread.setDaemon( true );
			return thread;
		} );
	}

	/**
	 * Returns the pool shared by all consumers of this JVM, with an idle
	 * timeout of 5 minutes.
	 */
	public static SharedWorkerPool shared()
	{
		return SHARED;
	}

	/**
	 * Returns the environment registered under the given name, creating it with
	 * the factory if this is the first use. Environments are kept for the
	 * lifetime of the pool: they are cheap once built, and a new consumer
	 * reusing the same name shares the same built environment.
	 */
	public LazyEnvironment environment( final String name, final Supplier< LazyEnvironment > factory )
	{
		return environments.computeIfAbsent( name, k -> factory.get() );
	}

	/**
	 * Borrows the worker registered under the given name, creating it with the
	 * given launcher if this is the first use. Any pending idle release of the
	 * worker is canceled, and its refcount is incremented. The given build
	 * listener (may be null) is registered on the environment via a fan-out
	 * listener, so that it receives the events of a build this borrow may
	 * trigger; it is unregistered again by {@link Lease#close}.
	 */
	public Lease borrow( final String name, final LazyEnvironment environment, final Function< Environment, Service > launcher, final BuildListener buildListener )
	{
		synchronized ( workers )
		{
			if ( buildListener != null )
			{
				final BuildFanout fanout = buildFanouts.computeIfAbsent( name, k -> {
					final BuildFanout f = new BuildFanout();
					environment.addBuildListener( f );
					return f;
				} );
				fanout.listeners.add( buildListener );
			}
			final SharedWorker shared = workers.computeIfAbsent( name, k -> new SharedWorker( new ResidentWorker( environment, launcher ) ) );
			if ( shared.idleTask != null )
			{
				shared.idleTask.cancel( false );
				shared.idleTask = null;
			}
			shared.refs++;
			return new Lease( this, name, shared.worker, buildListener );
		}
	}

	/**
	 * Releases one borrow of the worker registered under the given name,
	 * unregistering the build listener that came with the borrow. When the
	 * refcount reaches zero, an idle release is scheduled after
	 * {@link #idleTimeoutMinutes}: the worker is then removed from the pool and
	 * its process released, unless a new borrower took it in the meantime.
	 */
	public void release( final String name, final ResidentWorker worker, final BuildListener buildListener )
	{
		if ( buildListener != null )
		{
			final BuildFanout fanout = buildFanouts.get( name );
			if ( fanout != null )
				fanout.listeners.remove( buildListener );
		}
		synchronized ( workers )
		{
			final SharedWorker shared = workers.get( name );
			if ( shared != null && shared.worker == worker && --shared.refs <= 0 )
				shared.idleTask = idleScheduler.schedule( () -> releaseIfIdle( name, shared ), idleTimeoutMinutes, TimeUnit.MINUTES );
		}
	}

	/**
	 * Releases the worker of an idle {@link SharedWorker}, unless a new
	 * borrower took it in the meantime.
	 */
	private void releaseIfIdle( final String name, final SharedWorker shared )
	{
		synchronized ( workers )
		{
			if ( workers.get( name ) != shared || shared.refs > 0 )
				return;
			workers.remove( name );
			shared.worker.release();
		}
	}
}
