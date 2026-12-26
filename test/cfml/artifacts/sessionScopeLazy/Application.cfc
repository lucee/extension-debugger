component {
	this.name = "session-scope-lazy-dap-test";
	this.sessionManagement = true;
	// cfid/cftoken Set-Cookie headers are how the spec observes that the session was initialised.
	// Don't define onSessionStart here: with it, Lucee starts the session eagerly on every request.
	this.setClientCookies = true;
	this.applicationTimeout = createTimespan( 0, 1, 0, 0 );
}
