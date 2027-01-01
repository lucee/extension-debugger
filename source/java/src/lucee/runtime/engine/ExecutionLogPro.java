package lucee.runtime.engine;

public interface ExecutionLogPro extends ExecutionLog {
	default boolean isLineBased() {
		return false;
	}
}