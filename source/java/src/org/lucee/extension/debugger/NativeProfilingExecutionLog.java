package org.lucee.extension.debugger;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import lucee.runtime.PageContext;
import lucee.runtime.engine.ExecutionLogPro;

public final class NativeProfilingExecutionLog implements ExecutionLogPro {
	private static final String DELEGATE_CLASS = "lucee.runtime.engine.DebuggerExecutionLog";

	private final ExecutionLogPro delegate;
	private final Method lineBasedMethod;

	private PageContext pageContext;
	private ProfileCollector.RequestRecording recording;

	public NativeProfilingExecutionLog() {
		try {
			Class<?> delegateClass = Class.forName(DELEGATE_CLASS, true, getClass().getClassLoader());
			delegate = (ExecutionLogPro) delegateClass.getDeclaredConstructor().newInstance();
			lineBasedMethod = getLineBasedMethod(delegateClass);
		} catch (Exception e) {
			throw new IllegalStateException("Lucee's native debugger execution log cannot be delegated safely", e);
		}
	}

	NativeProfilingExecutionLog(ExecutionLogPro delegate) {
		this.delegate = delegate;
		lineBasedMethod = getLineBasedMethod(delegate.getClass());
	}

	private static Method getLineBasedMethod(Class<?> delegateClass) {
		try {
			return delegateClass.getMethod("isLineBased");
		} catch (NoSuchMethodException e) {
			return null;
		}
	}

	@Override
	public boolean isLineBased() {
		if (lineBasedMethod == null) {
			return false;
		}
		Object result = invoke(lineBasedMethod);
		return Boolean.TRUE.equals(result);
	}

	@Override
	public void init(PageContext pc, Map<String, String> arguments) {
		pageContext = pc;
		delegate.init(pc, arguments);
		recording = ProfileCollector.beginRequest(requestId(pc), (int) Thread.currentThread().getId());
	}

	@Override
	public void release() {
		try {
			captureQueries(pageContext, recording);
			ProfileCollector.completeRequest(recording);
		} finally {
			recording = null;
			try {
				delegate.release();
			} finally {
				pageContext = null;
			}
		}
	}

	@Override
	public void start(int pos, String id) {
		delegate.start(pos, id);
		if (recording != null && isLineBased()) {
			recording.startSpan(sourcePath(pageContext), pos, id, System.nanoTime());
		}
	}

	@Override
	public void end(int pos, String id) {
		if (recording != null && isLineBased()) {
			recording.endSpan(sourcePath(pageContext), pos, id, System.nanoTime());
		}
		delegate.end(pos, id);
	}

	private Object invoke(Method method, Object... args) {
		try {
			return method.invoke(delegate, args);
		} catch (InvocationTargetException e) {
			Throwable cause = e.getCause();
			throw new IllegalStateException("Delegated Lucee execution-log hook failed", cause == null ? e : cause);
		} catch (Exception e) {
			throw new IllegalStateException("Unable to invoke delegated Lucee execution-log hook", e);
		}
	}

	private static void captureQueries(PageContext pc, ProfileCollector.RequestRecording recording) {
		if (recording == null) {
			return;
		}
		try {
			Object debugger = invokeNoArg(pc, "getDebugger");
			Object queryEntries = invokeNoArg(debugger, "getQueries");
			if (!(queryEntries instanceof Iterable)) {
				throw new IllegalStateException("Lucee did not provide a query-entry collection");
			}
			for (Object queryEntry : (Iterable<?>) queryEntries) {
				Object rawDuration = invokeNoArg(queryEntry, "getExecutionTime");
				boolean durationIsMillis = false;
				if (!(rawDuration instanceof Number)) {
					rawDuration = invokeNoArg(queryEntry, "getExe");
					durationIsMillis = true;
				}
				if (!(rawDuration instanceof Number)) {
					throw new IllegalStateException("Lucee did not provide query execution time");
				}
				long durationNanos = ((Number) rawDuration).longValue();
				if (durationIsMillis) {
					durationNanos *= 1_000_000L;
				}

				Object rawSql = invokeNoArg(queryEntry, "getSQL");
				String sql = null;
				if (rawSql == null) {
					throw new IllegalStateException("Lucee did not provide query SQL text");
				} else if (rawSql instanceof String) {
					sql = (String) rawSql;
				} else if (rawSql != null) {
					Object sqlString = invokeNoArg(rawSql, "getSQLString");
					if (!(sqlString instanceof String)) {
						throw new IllegalStateException("Lucee did not provide query SQL text");
					}
					sql = (String) sqlString;
				}
				if (sql == null) {
					throw new IllegalStateException("Lucee did not provide query SQL text");
				}

				Object rawPath = invokeNoArg(queryEntry, "getSrc");
				String path = rawPath instanceof String ? (String) rawPath : sourcePath(rawPath);
				if (path != null && path.isEmpty()) {
					path = null;
				}
				Object templateLine = invokeNoArg(queryEntry, "getTemplateLine");
				Object rawLine = invokeNoArg(queryEntry, "getLine");
				if (!(rawLine instanceof Number)) {
					rawLine = fieldValue(templateLine, "line");
				}
				Integer line = rawLine instanceof Number && ((Number) rawLine).intValue() > 0
					? ((Number) rawLine).intValue()
					: null;
				recording.addQuery(path, line, durationNanos, sql);
			}
		} catch (Exception e) {
			ProfileCollector.failCapture(recording, "Lucee query profiling data could not be copied before request release");
		}
	}

	private static String requestId(PageContext pc) {
		Object id = invokeNoArg(pc, "getId");
		if (id == null) {
			id = invokeNoArg(pc, "getRequestId");
		}
		return id == null ? null : String.valueOf(id);
	}

	private static String sourcePath(PageContext pc) {
		if (pc == null) {
			return null;
		}
		Object pageSource = invokeNoArg(pc, "getCurrentPageSource");
		if (pageSource == null) {
			pageSource = invokeNoArg(pc, "getCurrentTemplatePageSource");
		}
		String path = sourcePath(pageSource);
		if (path != null) {
			return path;
		}
		Object frames = invokeNoArg(pc, "getDebuggerFrames");
		Object currentFrame = lastFrame(frames);
		if (currentFrame instanceof Map) {
			pageSource = ((Map<?, ?>) currentFrame).get("pageSource");
		} else if (currentFrame != null) {
			pageSource = fieldValue(currentFrame, "pageSource");
			if (pageSource == null) {
				pageSource = invokeNoArg(currentFrame, "getPageSource");
			}
		}
		return sourcePath(pageSource);
	}

	private static Object lastFrame(Object frames) {
		if (frames instanceof List && !((List<?>) frames).isEmpty()) {
			List<?> frameList = (List<?>) frames;
			return frameList.get(frameList.size() - 1);
		}
		if (frames instanceof Object[] && ((Object[]) frames).length > 0) {
			Object[] frameArray = (Object[]) frames;
			return frameArray[frameArray.length - 1];
		}
		return null;
	}

	private static String sourcePath(Object pageSource) {
		if (pageSource == null) {
			return null;
		}
		Object displayPath = invokeNoArg(pageSource, "getDisplayPath");
		if (displayPath instanceof String && !((String) displayPath).isEmpty()) {
			return (String) displayPath;
		}
		Object resource = invokeNoArg(pageSource, "getPhyscalFile");
		if (resource == null) {
			resource = invokeNoArg(pageSource, "getPhysicalFile");
		}
		Object absolutePath = invokeNoArg(resource, "getAbsolutePath");
		if (absolutePath instanceof String && !((String) absolutePath).isEmpty()) {
			return (String) absolutePath;
		}
		if (resource instanceof File) {
			return ((File) resource).getAbsolutePath();
		}
		return null;
	}

	private static Object fieldValue(Object instance, String name) {
		if (instance == null) {
			return null;
		}
		Class<?> current = instance.getClass();
		while (current != null) {
			try {
				Field field = current.getDeclaredField(name);
				field.setAccessible(true);
				return field.get(instance);
			} catch (Exception ignored) {
				current = current.getSuperclass();
			}
		}
		return null;
	}

	private static Object invokeNoArg(Object instance, String name) {
		if (instance == null) {
			return null;
		}
		try {
			return instance.getClass().getMethod(name).invoke(instance);
		} catch (Exception ignored) {
			return null;
		}
	}
}