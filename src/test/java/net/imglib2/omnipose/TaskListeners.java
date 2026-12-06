package net.imglib2.omnipose;

import java.util.function.Consumer;

import org.apposed.appose.TaskEvent;

/**
 * Ready-made task event consumers for the tests, in place of the removed
 * ApposeTaskListener.
 */
public class TaskListeners
{

	public static final Consumer< TaskEvent > STD = event -> {
		if ( event.message != null && !event.message.isEmpty() )
			System.out.println( event.responseType + " - " + event.message );
	};

	public static final Consumer< TaskEvent > VOID = event -> {};

	private TaskListeners()
	{}
}
