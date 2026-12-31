package lucee.runtime.engine;

public interface ExecutionLogPro extends ExecutionLog {
	boolean isLineBased();

	void start(int pos, int line, String id);

	void end(int pos, int line, String id);
}