package org.lucee.extension.debugger.extension;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import org.lucee.extension.debugger.Config;
import org.lucee.extension.debugger.DapServer;
import org.lucee.extension.debugger.EnvUtil;
import org.lucee.extension.debugger.Log;
import org.lucee.extension.debugger.ProfileCollector;
import org.lucee.extension.debugger.coreinject.NativeLuceeVm;

/**
 * Extension startup hook - instantiated by Lucee when the extension loads.
 * Uses Lucee's startup-hook mechanism (manifest attribute).
 *
 * Native-only mode: requires Lucee 7.1+ with DebuggerRegistry API.
 * No JDWP, no Java agent, no bytecode instrumentation.
 */
public class ExtensionActivator {
	private static NativeLuceeVm luceeVm;
	private static lucee.runtime.config.Config nativeConfig;
	private static ClassLoader luceeLoader;
	private static ClassLoader extensionLoader;
	private static boolean listenerRegistered = false;
	private static boolean alreadyActivated = false;
	private static boolean profilingLogInstalled;
	private static boolean profilingRestoreFailed;
	private static boolean previousExecutionLogEnabled;
	private static final String PROFILING_RECOVERY_FILE = ".luceedebug-recovery.properties";
	// Keep a static reference to prevent GC from collecting the instance
	// (Lucee's startup-hook discards its reference immediately)
	private static ExtensionActivator instance;

	/**
	 * Constructor called by Lucee's startup-hook mechanism.
	 * Lucee passes the Config object automatically.
	 * May be called multiple times (ConfigServer + each ConfigWeb).
	 */
	public ExtensionActivator(lucee.runtime.config.Config luceeConfig) {
		// Only activate once
		if (alreadyActivated) {
			return;
		}
		alreadyActivated = true;
		// Keep a reference to prevent GC
		instance = this;
		nativeConfig = luceeConfig;
		extensionLoader = this.getClass().getClassLoader();
		luceeLoader = luceeConfig.getClass().getClassLoader();

		try {
			String recoveryError;
			try {
				recoveryError = recoverInterruptedProfilingExecutionLog(nativeConfig, luceeLoader,
					getProfilingRecoveryFile(nativeConfig));
			} catch (Throwable e) {
				profilingRestoreFailed = true;
				recoveryError = "[luceedebug] Unable to locate the profiling recovery record: " + describeFailure(unwrapInvocationTarget(e));
			}
			if (recoveryError != null) {
				ProfileCollector.setUnavailable(recoveryError);
				Log.error(recoveryError);
			}

			// Get debug port - if not set, debugger is disabled
			int debugPort = EnvUtil.getDebuggerPort();
			if (debugPort < 0) {
				Log.info("Debugger disabled - set LUCEE_DAP_SECRET to enable");
				return;
			}
			Log.info("Extension activating");

			// Determine filesystem case sensitivity from Lucee's config location
			String configPath = luceeConfig.getConfigDir().getAbsolutePath();
			boolean fsCaseSensitive = Config.checkIfFileSystemIsCaseSensitive(configPath);

			// Create luceedebug config
			Config config = new Config(fsCaseSensitive);

			// Set Lucee classloader for reflection access to core classes
			NativeLuceeVm.setLuceeClassLoader(luceeLoader);

			// Create NativeLuceeVm
			luceeVm = new NativeLuceeVm(config);

			// Start DAP server in background thread (createForSocket blocks forever)
			// Listener registration is deferred until DAP client connects with secret
			final int port = debugPort;
			final String host = EnvUtil.getDebuggerHost();
			final Config finalConfig = config;
		Thread dapThread = new Thread(() -> {
			// Use System.out directly to ensure we see output even if Log class has issues
			System.out.println("[luceedebug] DAP server thread started");
			System.out.flush();
			try {
				System.out.println("[luceedebug] Calling DapServer.createForSocket on " + host + ":" + port);
				System.out.flush();
				DapServer.createForSocket(luceeVm, finalConfig, host, port);
				// This line should never be reached - createForSocket loops forever
				System.out.println("[luceedebug] DAP server createForSocket returned unexpectedly");
			} catch (Throwable t) {
				System.out.println("[luceedebug] DAP server thread failed: " + t.getClass().getName() + ": " + t.getMessage());
				t.printStackTrace(System.out);
				Log.error("DAP server thread failed", t);
			}
			System.out.println("[luceedebug] DAP server thread exiting");
		}, "luceedebug-dap-server");
		dapThread.setDaemon(true);
		dapThread.setUncaughtExceptionHandler((t, e) -> {
			System.out.println("[luceedebug] DAP thread died with uncaught exception: " + e.getClass().getName() + ": " + e.getMessage());
			e.printStackTrace(System.out);
		});
		dapThread.start();

		Log.info("Native mode, DAP server starting on " + host + ":" + debugPort);
		} catch (Throwable t) {
			System.out.println("[luceedebug] Extension activation failed: " + t.getClass().getName() + ": " + t.getMessage());
			t.printStackTrace(System.out);
			Log.error("Extension activation failed", t);
		}
	}

	/**
	 * Register the debugger listener with Lucee using the client-provided secret.
	 * Called from DapServer.attach() when client connects.
	 * Secret is validated on every connection, not just the first one.
	 *
	 * @param secret The secret from launch.json
	 * @return null on success; an error message string on failure (suitable for surfacing to the IDE)
	 */
	public static synchronized String registerListener(String secret) {
		if (luceeLoader == null || extensionLoader == null) {
			String msg = "Cannot register listener - extension not initialized";
			Log.error(msg);
			return msg;
		}
		if (secret == null || secret.trim().isEmpty()) {
			String msg = "Cannot register listener - no secret provided";
			Log.error(msg);
			return msg;
		}
		// Always validate secret, even if already registered
		String expectedSecret = EnvUtil.getDebuggerSecret();
		if (expectedSecret == null || !expectedSecret.equals(secret.trim())) {
			String msg = "Invalid secret";
			Log.error(msg);
			return msg;
		}
		// Only register with Lucee once
		if (!listenerRegistered) {
			String reason = registerNativeDebuggerListener(luceeLoader, extensionLoader, secret.trim());
			if (reason != null) {
				return reason;
			}
			listenerRegistered = true;
		}
		String profilingReason = installProfilingExecutionLog(nativeConfig, luceeLoader, extensionLoader);
		if (profilingReason != null) {
			ProfileCollector.setUnavailable(profilingReason);
			Log.info("[luceedebug] Native profiling unavailable: " + profilingReason);
		}
		return null;
	}

	/**
	 * Check if listener is already registered.
	 */
	public static boolean isListenerRegistered() {
		return listenerRegistered;
	}

	/**
	 * Check if the extension was actually activated by Lucee (native mode).
	 * In agent mode, the class exists but wasn't activated via startup-hook.
	 */
	public static boolean isNativeModeActive() {
		return alreadyActivated;
	}

	public static synchronized void endProfilingSession() {
		ProfileCollector.clearSession();
		if (!profilingLogInstalled) {
			return;
		}
		FactoryDetails current = readFactoryDetails(getExecutionLogFactory(nativeConfig));
		if (!"org.lucee.extension.debugger.NativeProfilingExecutionLog".equals(current.className)) {
			profilingLogInstalled = false;
			profilingRestoreFailed = false;
			ProfileCollector.setUnavailable("The Lucee execution log changed during profiling; the current configuration was left unchanged");
			Log.info("[luceedebug] Lucee execution log changed during profiling; leaving its current configuration unchanged");
			return;
		}
		if (!current.argumentsKnown || !current.argumentsEmpty) {
			profilingRestoreFailed = true;
			ProfileCollector.setUnavailable("Unable to verify the installed profiling logger arguments for safe restoration");
			Log.error("[luceedebug] Unable to verify the profiling logger arguments; leaving the current configuration unchanged");
			return;
		}
		try {
			updateExecutionLog(nativeConfig, luceeLoader,
				createClassDefinition(luceeLoader, nativeConfig, "lucee.runtime.engine.DebuggerExecutionLog", false),
				createEmptyStruct(luceeLoader), previousExecutionLogEnabled);
			FactoryDetails restored = readFactoryDetails(getExecutionLogFactory(nativeConfig));
			if (!"lucee.runtime.engine.DebuggerExecutionLog".equals(restored.className)
				|| !restored.argumentsKnown || !restored.argumentsEmpty) {
				throw new IllegalStateException("[luceedebug] Lucee did not restore its previous debugger execution log");
			}
			Files.deleteIfExists(getProfilingRecoveryFile(nativeConfig).toPath());
			profilingLogInstalled = false;
			profilingRestoreFailed = false;
			ProfileCollector.setUnavailable("Native profiling collector is not installed for the active DAP session");
			Log.info("[luceedebug] Restored Lucee's native debugger execution log");
		} catch (Throwable e) {
			profilingRestoreFailed = true;
			ProfileCollector.setUnavailable("Unable to restore Lucee's previous execution-log configuration");
			Log.error("[luceedebug] Failed to restore Lucee's previous execution-log configuration", e);
		}
	}

	private static String installProfilingExecutionLog(lucee.runtime.config.Config config, ClassLoader luceeLoader, ClassLoader extensionLoader) {
		if (profilingRestoreFailed) {
			return "A previous profiling logger could not be restored safely; profiling remains disabled";
		}
		if (profilingLogInstalled) {
			FactoryDetails current = readFactoryDetails(getExecutionLogFactory(config));
			if ("org.lucee.extension.debugger.NativeProfilingExecutionLog".equals(current.className)
				&& current.argumentsKnown && current.argumentsEmpty) {
				ProfileCollector.setAvailable();
				return null;
			}
			return "The profiling execution log is no longer the active Lucee logger";
		}
		if (config == null || luceeLoader == null || extensionLoader == null) {
			return "Native Lucee configuration is unavailable";
		}

		boolean executionLogEnabled = Boolean.TRUE.equals(invokeNoArg(config, "getExecutionLogEnabled"));
		if (!executionLogEnabled) {
			return "Lucee execution logging is disabled; profiling cannot safely enable it";
		}
		FactoryDetails previous = readFactoryDetails(getExecutionLogFactory(config));
		if (!"lucee.runtime.engine.DebuggerExecutionLog".equals(previous.className)) {
			return "Profiling requires Lucee's default DebuggerExecutionLog; the configured logger was left unchanged";
		}
		if (!previous.argumentsKnown || !previous.argumentsEmpty) {
			return "The existing DebuggerExecutionLog arguments could not be captured and restored safely";
		}

		String compatibilityError = verifyProfilingExecutionLog(luceeLoader, extensionLoader);
		if (compatibilityError != null) {
			return compatibilityError;
		}

		try {
			previousExecutionLogEnabled = readPersistedExecutionLogEnabled(config, luceeLoader);
			writeProfilingRecoveryRecord(getProfilingRecoveryFile(config), previous.className, previousExecutionLogEnabled);
			Object classDefinition = createClassDefinition(luceeLoader, config,
				"org.lucee.extension.debugger.NativeProfilingExecutionLog", true);
			validateClassDefinitionBeforeUpdate(classDefinition, extensionLoader,
				"org.lucee.extension.debugger.NativeProfilingExecutionLog", () -> {
					profilingLogInstalled = true;
					updateExecutionLog(config, luceeLoader, classDefinition, createEmptyStruct(luceeLoader), true);
				});
			FactoryDetails installed = readFactoryDetails(getExecutionLogFactory(config));
			if (!"org.lucee.extension.debugger.NativeProfilingExecutionLog".equals(installed.className)) {
				throw new IllegalStateException("Lucee did not activate the profiling execution log");
			}
			ProfileCollector.setAvailable();
			Log.info("[luceedebug] Installed the delegating native profiling execution log");
			return null;
		} catch (Throwable e) {
			Throwable cause = unwrapInvocationTarget(e);
			Log.error("[luceedebug] Unable to install the native profiling execution log", cause);
			endProfilingSession();
			return "Unable to install a restorable native profiling execution log: " + describeFailure(cause);
		}
	}

	static String recoverInterruptedProfilingExecutionLog(Object config, ClassLoader luceeLoader, File recoveryFile) {
		if (recoveryFile == null || !recoveryFile.exists()) {
			return null;
		}
		try {
			RecoveryRecord record = readProfilingRecoveryRecord(recoveryFile);
			FactoryDetails current = readFactoryDetails(getExecutionLogFactory(config));
			if ("org.lucee.extension.debugger.NativeProfilingExecutionLog".equals(current.className)
				&& current.argumentsKnown && current.argumentsEmpty) {
				updateExecutionLog(config, luceeLoader,
					createClassDefinition(luceeLoader, config, record.loggerClass, false),
					createEmptyStruct(luceeLoader), record.enabled);
				FactoryDetails restored = readFactoryDetails(getExecutionLogFactory(config));
				if (!record.loggerClass.equals(restored.className) || !restored.argumentsKnown || !restored.argumentsEmpty) {
					throw new IllegalStateException("Lucee did not activate the saved execution-log configuration");
				}
			}
			else if (!record.loggerClass.equals(current.className) || !current.argumentsKnown || !current.argumentsEmpty) {
				profilingRestoreFailed = true;
				return "An interrupted profiling recovery record was found, but Lucee's execution log has changed; leaving the current configuration untouched";
			}
			Files.deleteIfExists(recoveryFile.toPath());
			profilingLogInstalled = false;
			profilingRestoreFailed = false;
			ProfileCollector.setUnavailable("Native profiling collector is not installed for the active DAP session");
			Log.info("[luceedebug] Recovered Lucee's execution-log configuration after an interrupted profiling session");
			return null;
		} catch (Throwable e) {
			profilingRestoreFailed = true;
			String reason = "[luceedebug] Unable to recover the previous execution-log configuration safely: " + describeFailure(unwrapInvocationTarget(e));
			Log.error(reason, unwrapInvocationTarget(e));
			return reason;
		}
	}

	private static File getProfilingRecoveryFile(Object config) {
		Object configDirectory = invokeNoArg(config, "getConfigDir");
		Object absolutePath = invokeNoArg(configDirectory, "getAbsolutePath");
		if (!(absolutePath instanceof String)) {
			throw new IllegalStateException("Lucee's configuration directory is unavailable for profiling recovery");
		}
		return new File((String) absolutePath, PROFILING_RECOVERY_FILE);
	}

	private static boolean readPersistedExecutionLogEnabled(Object config, ClassLoader luceeLoader) throws Exception {
		Object configAdmin = createConfigAdmin(config, luceeLoader);
		Object root = readField(configAdmin, "root");
		Class<?> configUtilClass = luceeLoader.loadClass("lucee.runtime.config.ConfigUtil");
		Method getAsStruct = findMethod(configUtilClass, "getAsStruct", 2, String.class, root.getClass());
		Object executionLog = invokeMethod(getAsStruct, null, "executionLog", root);
		if (executionLog == null) {
			return false;
		}
		Class<?> configFactoryClass = luceeLoader.loadClass("lucee.runtime.config.ConfigFactoryImpl");
		Method getAttribute = findMethod(configFactoryClass, "getAttr", 3, config.getClass(), executionLog.getClass(), String.class);
		Object enabled = invokeMethod(getAttribute, null, config, executionLog, "enabled");
		if (enabled == null) {
			return false;
		}
		if (enabled instanceof Boolean) {
			return (Boolean) enabled;
		}
		if ("true".equalsIgnoreCase(enabled.toString())) {
			return true;
		}
		if ("false".equalsIgnoreCase(enabled.toString())) {
			return false;
		}
		throw new IllegalStateException("Persisted Lucee execution-log enabled setting is not a boolean");
	}

	private static Object readField(Object instance, String fieldName) throws Exception {
		Class<?> current = instance.getClass();
		while (current != null) {
			try {
				Field field = current.getDeclaredField(fieldName);
				field.setAccessible(true);
				return field.get(instance);
			} catch (NoSuchFieldException e) {
				current = current.getSuperclass();
			}
		}
		throw new NoSuchFieldException("Unable to find Lucee configuration field " + fieldName);
	}

	private static Method findMethod(Class<?> type, String name, int parameterCount, Class<?>... arguments) throws NoSuchMethodException {
		List<Method> methods = new ArrayList<>();
		for (Method method : type.getMethods()) {
			methods.add(method);
		}
		for (Class<?> current = type; current != null; current = current.getSuperclass()) {
			for (Method method : current.getDeclaredMethods()) {
				methods.add(method);
			}
		}
		for (Method method : methods) {
			if (!name.equals(method.getName()) || method.getParameterTypes().length != parameterCount) {
				continue;
			}
			Class<?>[] parameters = method.getParameterTypes();
			boolean matches = true;
			for (int i = 0; i < arguments.length; i++) {
				if (!parameters[i].isAssignableFrom(arguments[i])) {
					matches = false;
					break;
				}
			}
			if (matches) {
				method.setAccessible(true);
				return method;
			}
		}
		throw new NoSuchMethodException("Unable to find compatible " + type.getName() + "." + name);
	}

	private static void writeProfilingRecoveryRecord(File recoveryFile, String loggerClass, boolean enabled) throws IOException {
		Properties properties = new Properties();
		properties.setProperty("loggerClass", loggerClass);
		properties.setProperty("argumentsEmpty", "true");
		properties.setProperty("enabled", Boolean.toString(enabled));
		Path recoveryPath = recoveryFile.toPath();
		Path directory = recoveryPath.getParent();
		Files.createDirectories(directory);
		Path temporary = Files.createTempFile(directory, recoveryFile.getName(), ".tmp");
		try {
			try (FileOutputStream output = new FileOutputStream(temporary.toFile())) {
				properties.store(output, "luceedebug profiling execution-log recovery");
				output.getFD().sync();
			}
			try {
				Files.move(temporary, recoveryPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
			} catch (AtomicMoveNotSupportedException e) {
				Files.move(temporary, recoveryPath, StandardCopyOption.REPLACE_EXISTING);
			}
		} finally {
			Files.deleteIfExists(temporary);
		}
	}

	private static RecoveryRecord readProfilingRecoveryRecord(File recoveryFile) throws IOException {
		Properties properties = new Properties();
		try (FileInputStream input = new FileInputStream(recoveryFile)) {
			properties.load(input);
		}
		String loggerClass = properties.getProperty("loggerClass");
		String argumentsEmpty = properties.getProperty("argumentsEmpty");
		String enabled = properties.getProperty("enabled");
		if (!"lucee.runtime.engine.DebuggerExecutionLog".equals(loggerClass)
			|| !"true".equalsIgnoreCase(argumentsEmpty)
			|| !("true".equalsIgnoreCase(enabled) || "false".equalsIgnoreCase(enabled))) {
			throw new IOException("Invalid profiling execution-log recovery record");
		}
		return new RecoveryRecord(loggerClass, Boolean.parseBoolean(enabled));
	}

	private static final class RecoveryRecord {
		private final String loggerClass;
		private final boolean enabled;

		private RecoveryRecord(String loggerClass, boolean enabled) {
			this.loggerClass = loggerClass;
			this.enabled = enabled;
		}
	}

	private static String verifyProfilingExecutionLog(ClassLoader luceeLoader, ClassLoader extensionLoader) {
		try {
			String queryCollectionError = verifyQueryCollection(luceeLoader);
			if (queryCollectionError != null) {
				return queryCollectionError;
			}
			Class<?> executionLogPro = luceeLoader.loadClass("lucee.runtime.engine.ExecutionLogPro");
			Class<?> debuggerLog = luceeLoader.loadClass("lucee.runtime.engine.DebuggerExecutionLog");
			Class<?> profilingLog = extensionLoader.loadClass("org.lucee.extension.debugger.NativeProfilingExecutionLog");
			if (!executionLogPro.isAssignableFrom(debuggerLog)) {
				return "This Lucee runtime does not expose line-aware native execution logging";
			}
			if (!executionLogPro.isAssignableFrom(profilingLog)) {
				return "The extension profiling collector is not compatible with Lucee's line-aware execution-log interface";
			}
			Object collector = profilingLog.getConstructor().newInstance();
			for (Method method : executionLogPro.getMethods()) {
				if (Modifier.isAbstract(method.getModifiers())) {
					Method delegateMethod = debuggerLog.getMethod(method.getName(), method.getParameterTypes());
					if (Modifier.isAbstract(delegateMethod.getModifiers())) {
						return "Lucee's native debugger execution log does not implement " + method.getName();
					}
					Method collectorMethod = profilingLog.getMethod(method.getName(), method.getParameterTypes());
					if (Modifier.isAbstract(collectorMethod.getModifiers())) {
						return "The profiling execution log does not implement " + method.getName();
					}
				}
			}
			profilingLog.getMethod("isLineBased").invoke(collector);
			return null;
		} catch (Throwable e) {
			return "Safe delegation to Lucee's native execution log could not be verified: " + e.getMessage();
		}
	}

	private static String verifyQueryCollection(ClassLoader luceeLoader) {
		try {
			Class<?> debugger = luceeLoader.loadClass("lucee.runtime.debug.Debugger");
			Class<?> pageContextImpl = luceeLoader.loadClass("lucee.runtime.PageContextImpl");
			Class<?> debuggerFromPageContext = pageContextImpl.getMethod("getDebugger").getReturnType();
			if (!debugger.isAssignableFrom(debuggerFromPageContext)) {
				return "Lucee's request context does not expose the expected debugger query API";
			}
			Method getQueries = debugger.getMethod("getQueries");
			if (!Iterable.class.isAssignableFrom(getQueries.getReturnType())) {
				return "Lucee's per-request debugger does not expose a query-entry collection";
			}
			Class<?> queryEntry = luceeLoader.loadClass("lucee.runtime.debug.QueryEntry");
			Method getSql = queryEntry.getMethod("getSQL");
			Class<?> sqlType = getSql.getReturnType();
			if (sqlType != String.class) {
				sqlType.getMethod("getSQLString");
			}
			try {
				queryEntry.getMethod("getExecutionTime");
			} catch (NoSuchMethodException e) {
				queryEntry.getMethod("getExe");
			}
			return null;
		} catch (Throwable e) {
			return "Lucee's per-request query timing and SQL APIs could not be verified: " + e.getMessage();
		}
	}

	private static Object getExecutionLogFactory(Object config) {
		return invokeNoArg(config, "getExecutionLogFactory");
	}

	private static FactoryDetails readFactoryDetails(Object factory) {
		String className = null;
		boolean argumentsKnown = false;
		boolean argumentsEmpty = true;
		if (factory == null) {
			return new FactoryDetails(null, false, false);
		}
		Class<?> current = factory.getClass();
		while (current != null) {
			for (Field field : current.getDeclaredFields()) {
				try {
					field.setAccessible(true);
					Object value = field.get(factory);
					String fieldName = field.getName().toLowerCase();
					String foundClassName = executionLogClassName(fieldName, value);
					if (foundClassName != null) {
						className = foundClassName;
					}
					if (fieldName.contains("arg") || value instanceof Map || isStruct(value)) {
						argumentsKnown = true;
						argumentsEmpty &= isEmptyArguments(value);
					}
				} catch (Exception ignored) {
					return new FactoryDetails(null, false, false);
				}
			}
			current = current.getSuperclass();
		}
		return new FactoryDetails(className, argumentsKnown, argumentsEmpty);
	}

	private static String executionLogClassName(String fieldName, Object value) {
		if (value instanceof Class) {
			return ((Class<?>) value).getName();
		}
		if (value instanceof String && fieldName.contains("class")) {
			return (String) value;
		}
		Object name = invokeNoArg(value, "getClassName");
		return name instanceof String ? (String) name : null;
	}

	private static boolean isStruct(Object value) {
		if (value == null) {
			return false;
		}
		Class<?> current = value.getClass();
		while (current != null) {
			for (Class<?> interfaceClass : current.getInterfaces()) {
				if (isStructInterface(interfaceClass)) {
					return true;
				}
			}
			current = current.getSuperclass();
		}
		return false;
	}

	private static boolean isStructInterface(Class<?> interfaceClass) {
		if ("lucee.runtime.type.Struct".equals(interfaceClass.getName())) {
			return true;
		}
		for (Class<?> parent : interfaceClass.getInterfaces()) {
			if (isStructInterface(parent)) {
				return true;
			}
		}
		return false;
	}

	private static boolean isEmptyArguments(Object value) {
		if (value == null) {
			return true;
		}
		if (value instanceof Map) {
			return ((Map<?, ?>) value).isEmpty();
		}
		Object size = invokeNoArg(value, "size");
		return size instanceof Number && ((Number) size).intValue() == 0;
	}

	private static Object createConfigAdmin(Object config, ClassLoader luceeLoader) throws Exception {
		Class<?> configAdminClass = luceeLoader.loadClass("lucee.runtime.config.ConfigAdmin");
		return createConfigAdmin(configAdminClass, config);
	}

	static Object createConfigAdmin(Class<?> configAdminClass, Object config) throws Exception {
		List<Method> candidates = new ArrayList<>();
		for (Method method : configAdminClass.getMethods()) {
			if (!"newInstance".equals(method.getName()) || !Modifier.isStatic(method.getModifiers())) {
				continue;
			}
			Class<?>[] parameters = method.getParameterTypes();
			if (parameters.length == 3 && parameters[0].isAssignableFrom(config.getClass())
				&& !parameters[1].isPrimitive() && parameters[2] == boolean.class) {
				candidates.add(method);
			}
		}
		if (candidates.isEmpty()) {
			throw new IllegalStateException("No password-optional ConfigAdmin.newInstance(Config, Password, boolean) method was found");
		}
		if (candidates.size() > 1) {
			List<Method> exactConfigMatches = new ArrayList<>();
			for (Method candidate : candidates) {
				if (candidate.getParameterTypes()[0] == config.getClass()) {
					exactConfigMatches.add(candidate);
				}
			}
			if (exactConfigMatches.size() == 1) {
				candidates = exactConfigMatches;
			} else {
				throw new IllegalStateException("Multiple compatible password-optional ConfigAdmin.newInstance methods were found");
			}
		}
		return invokeMethod(candidates.get(0), null, config, null, true);
	}

	private static Object createClassDefinition(ClassLoader classLoader, Object config, String className, boolean extensionClass) throws Exception {
		Class<?> classDefImplClass = classLoader.loadClass("lucee.transformer.library.ClassDefinitionImpl");
		if (!extensionClass) {
			return classDefImplClass.getConstructor(String.class).newInstance(className);
		}
		return classDefImplClass.getConstructor(String.class, String.class)
			.newInstance(className, "org.lucee:debugger:" + org.lucee.extension.debugger.Version.VERSION);
	}

	static void validateClassDefinitionBeforeUpdate(Object classDefinition, ClassLoader extensionLoader, String className,
		ProfileLogUpdate update) throws Exception {
		Class<?> expectedClass = extensionLoader.loadClass(className);
		Object resolvedClass = invokeMethod(classDefinition.getClass().getMethod("getClazz"), classDefinition);
		if (resolvedClass != expectedClass) {
			throw new IllegalStateException("Lucee resolved the profiling execution log through a different classloader");
		}
		update.update();
	}

	@FunctionalInterface
	interface ProfileLogUpdate {
		void update() throws Exception;
	}

	private static Object createEmptyStruct(ClassLoader luceeLoader) throws Exception {
		return luceeLoader.loadClass("lucee.runtime.type.StructImpl").getConstructor().newInstance();
	}

	private static void updateExecutionLog(Object config, ClassLoader luceeLoader, Object classDefinition, Object arguments, boolean enabled) throws Exception {
		ExecutionLogConfigurationReset configurationReset = prepareExecutionLogConfigurationReset(config, luceeLoader);
		Object configAdmin = createConfigAdmin(config, luceeLoader);
		Class<?> configAdminClass = configAdmin.getClass();
		Class<?> classDefClass = luceeLoader.loadClass("lucee.runtime.db.ClassDefinition");
		Class<?> structClass = luceeLoader.loadClass("lucee.runtime.type.Struct");
		Method updateMethod = configAdminClass.getMethod("updateExecutionLog", classDefClass, structClass, boolean.class);
		try {
			invokeMethod(updateMethod, configAdmin, classDefinition, arguments, enabled);
			invokeMethod(configAdminClass.getMethod("storeAndReload"), configAdmin);
			configurationReset.reset();
		} catch (Exception | Error failure) {
			try {
				configurationReset.reset();
			} catch (Exception | Error resetFailure) {
				failure.addSuppressed(resetFailure);
			}
			throw failure;
		}
	}

	private static ExecutionLogConfigurationReset prepareExecutionLogConfigurationReset(Object config, ClassLoader luceeLoader) throws Exception {
		Class<?> configUtilClass = luceeLoader.loadClass("lucee.runtime.config.ConfigUtil");
		Class<?> configClass = luceeLoader.loadClass("lucee.runtime.config.Config");
		Method getConfigServer = configUtilClass.getMethod("getConfigServerImpl", configClass);
		Object configServer = invokeMethod(getConfigServer, null, config);
		if (configServer == null) {
			throw new IllegalStateException("Lucee's server configuration is unavailable for execution-log factory refresh");
		}
		Method resetEnabled = configServer.getClass().getMethod("resetExecutionLogEnabled");
		Method resetFactory = configServer.getClass().getMethod("resetExecutionLogFactory");
		return new ExecutionLogConfigurationReset(configServer, resetEnabled, resetFactory);
	}

	private static final class ExecutionLogConfigurationReset {
		private final Object configServer;
		private final Method resetEnabled;
		private final Method resetFactory;

		private ExecutionLogConfigurationReset(Object configServer, Method resetEnabled, Method resetFactory) {
			this.configServer = configServer;
			this.resetEnabled = resetEnabled;
			this.resetFactory = resetFactory;
		}

		private void reset() throws Exception {
			invokeMethod(resetEnabled, configServer);
			invokeMethod(resetFactory, configServer);
		}
	}

	private static Object invokeMethod(Method method, Object instance, Object... arguments) throws Exception {
		try {
			return method.invoke(instance, arguments);
		} catch (InvocationTargetException e) {
			Throwable cause = unwrapInvocationTarget(e);
			if (cause instanceof Exception) {
				throw (Exception) cause;
			}
			if (cause instanceof Error) {
				throw (Error) cause;
			}
			throw new IllegalStateException("Reflective Lucee invocation failed", cause);
		}
	}

	private static Throwable unwrapInvocationTarget(Throwable failure) {
		Throwable cause = failure;
		while (cause instanceof InvocationTargetException && ((InvocationTargetException) cause).getCause() != null) {
			cause = ((InvocationTargetException) cause).getCause();
		}
		return cause;
	}

	private static String describeFailure(Throwable failure) {
		String message = failure.getMessage();
		return message == null || message.trim().isEmpty()
			? failure.getClass().getName()
			: failure.getClass().getName() + ": " + message;
	}

	private static Object invokeNoArg(Object instance, String methodName) {
		if (instance == null) {
			return null;
		}
		try {
			return instance.getClass().getMethod(methodName).invoke(instance);
		} catch (Exception ignored) {
			return null;
		}
	}

	private static final class FactoryDetails {
		private final String className;
		private final boolean argumentsKnown;
		private final boolean argumentsEmpty;

		private FactoryDetails(String className, boolean argumentsKnown, boolean argumentsEmpty) {
			this.className = className;
			this.argumentsKnown = argumentsKnown;
			this.argumentsEmpty = argumentsEmpty;
		}
	}


	/**
	 * Register native debugger listener using cross-classloader proxy.
	 * DebuggerRegistry and DebuggerListener are in Lucee's core (luceeLoader).
	 * NativeDebuggerListener is in our extension bundle (extensionLoader).
	 * Requires the correct secret to register.
	 *
	 * @return null on success; an error message string on failure (suitable for surfacing to the IDE)
	 */
	private static String registerNativeDebuggerListener(ClassLoader luceeLoader, ClassLoader extensionLoader, String secret) {
		try {
			// Load Lucee core classes
			Class<?> registryClass = luceeLoader.loadClass("lucee.runtime.debug.DebuggerRegistry");
			Class<?> listenerInterface = luceeLoader.loadClass("lucee.runtime.debug.DebuggerListener");
			Class<?> pageContextClass = luceeLoader.loadClass("lucee.runtime.PageContext");

			// Load our implementation from extension bundle
			Class<?> nativeListenerClass = extensionLoader.loadClass(
				"org.lucee.extension.debugger.coreinject.NativeDebuggerListener");

			// Cache method lookups
			final Method getNameMethod = nativeListenerClass.getMethod("getName");
			final Method onSuspendMethod = nativeListenerClass.getMethod("onSuspend",
				pageContextClass, String.class, int.class, String.class);
			final Method onResumeMethod = nativeListenerClass.getMethod("onResume", pageContextClass);
			final Method onRequestEndMethod = nativeListenerClass.getMethod("onRequestEnd", pageContextClass);
			final Method shouldSuspendMethod = nativeListenerClass.getMethod("shouldSuspend",
				pageContextClass, String.class, int.class);
			final Method isDapClientConnectedMethod = nativeListenerClass.getMethod("isDapClientConnected");
			final Method onExceptionMethod = nativeListenerClass.getMethod("onException",
				pageContextClass, Throwable.class, boolean.class);
			final Method onOutputMethod = nativeListenerClass.getMethod("onOutput",
				String.class, boolean.class);
			final Method onFunctionEntryMethod = nativeListenerClass.getMethod("onFunctionEntry",
				pageContextClass, String.class, String.class, String.class, int.class);

			// Create proxy in Lucee's classloader, delegating to extension's implementation
			Object listenerProxy = Proxy.newProxyInstance(
				luceeLoader,
				new Class<?>[] { listenerInterface },
				(proxy, method, args) -> {
					try {
						switch (method.getName()) {
							case "getApiVersion": return 1;
							case "getName": return getNameMethod.invoke(null);
							case "isClientConnected": return isDapClientConnectedMethod.invoke(null);
							case "onSuspend": return onSuspendMethod.invoke(null, args);
							case "onResume": return onResumeMethod.invoke(null, args);
							case "onRequestEnd": return onRequestEndMethod.invoke(null, args);
							case "shouldSuspend": return shouldSuspendMethod.invoke(null, args);
							case "onException": return onExceptionMethod.invoke(null, args);
							case "onOutput": return onOutputMethod.invoke(null, args);
							case "onFunctionEntry": return onFunctionEntryMethod.invoke(null, args);
							default: return null;
						}
					} catch (InvocationTargetException e) {
						Throwable cause = e.getCause();
						Log.error("Proxy invocation failed for " + method.getName(), cause);
						// Return safe defaults for boolean methods
						if (method.getReturnType() == boolean.class) return false;
						return null;
					}
				}
			);

			// Register with Lucee (requires secret) - new String-returning API (null = OK, else reason)
			Method register = registryClass.getMethod("register", listenerInterface, String.class);
			String reason = (String) register.invoke(null, listenerProxy, secret);

			if (reason == null) {
				Log.info("Registered native debugger listener");
				return null;
			}
			Log.error("Debugger registration rejected - " + reason);
			return reason;
		} catch (ClassNotFoundException e) {
			String msg = "DebuggerRegistry not found - requires Lucee 7.1+";
			Log.info(msg);
			return msg;
		} catch (NoSuchMethodException e) {
			String msg = "DebuggerRegistry.register(listener, secret) not found - requires updated Lucee 7.1+";
			Log.error(msg);
			return msg;
		} catch (Throwable e) {
			Log.error("Failed to register listener", e);
			return "Failed to register listener: " + e.getMessage();
		}
	}

	// Note: finalize() was removed - it was being called by GC prematurely
	// and shutting down the DAP server. Now we keep a static reference to
	// prevent GC, and rely on DapServer.shutdown() being called explicitly
	// (via system properties) when the extension is reinstalled.
}
