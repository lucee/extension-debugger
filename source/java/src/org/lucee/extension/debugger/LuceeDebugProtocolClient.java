package org.lucee.extension.debugger;

import java.util.Map;

import org.eclipse.lsp4j.debug.services.IDebugProtocolClient;
import org.eclipse.lsp4j.jsonrpc.services.JsonNotification;

public interface LuceeDebugProtocolClient extends IDebugProtocolClient {
	@JsonNotification("lucee/profile")
	void profile(Map<String, Object> body);
}