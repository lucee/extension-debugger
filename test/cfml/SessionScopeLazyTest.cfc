/**
 * Stopping in a frame must not initialise the session scope.
 *
 * pageContext.sessionScope() initialises the session (allocates it, runs
 * onSessionStart, and makes Lucee queue the cfid/cftoken Set-Cookie headers).
 * Resolving it for every frame means that merely debugging a request changes
 * its behaviour. The session must only be touched once a client asks for the
 * scopes of a frame.
 *
 * The cfid/cftoken Set-Cookie headers are the signal, as the target app has no
 * onSessionStart (when one is defined, Lucee starts the session eagerly anyway).
 */
component extends="org.lucee.cfml.test.LuceeTestCase" labels="dap" {

	include "DapTestCase.cfm";

	variables.targetFile = "";

	variables.lines = {
		debugLine: 3 // sessionScopeLazy/index.cfm: var debugLine = "inspect here";
	};

	function beforeAll() {
		setupDap();
		variables.targetFile = getArtifactPath( "sessionScopeLazy/index.cfm" );
	}

	function run( testResults, testBox ) {
		describe( "DAP session scope initialisation", function() {

			beforeEach( function() {
				dap.drainEvents();
			} );

			afterEach( function() {
				clearBreakpoints( variables.targetFile );

				for ( var threadId in dap.getSuspendedThreadIds() ) {
					try {
						dap.continueThread( threadId );
					} catch ( any e ) {
						systemOutput( "afterEach: continue thread #threadId# ignored: #e.message#", true );
					}
				}

				try {
					waitForHttpComplete( 3000 );
				} catch ( any e ) {
					systemOutput( "afterEach: http drain timeout ignored: #e.message#", true );
				}

				dap.drainEvents();
			} );

			it( title="stopping in a frame does not initialise the session", body=function() {
				dap.setBreakpoints( variables.targetFile, [ lines.debugLine ] );
				triggerArtifact( "sessionScopeLazy/index.cfm" );

				var stopped = dap.waitForEvent( "stopped", 2000 );
				var threadId = stopped.body.threadId;

				// fetching the stack builds the frames, which must not touch the session
				getTopFrame( threadId );

				dap.continueThread( threadId );
				var result = waitForHttpComplete();

				expect( hasSessionCookies( result.headers ) ).toBeFalse( "no cfid/cftoken expected. Got: #serializeJSON( result.headers )#" );
			} );

			it( title="requesting the scopes of a frame initialises the session", body=function() {
				dap.setBreakpoints( variables.targetFile, [ lines.debugLine ] );
				triggerArtifact( "sessionScopeLazy/index.cfm" );

				var stopped = dap.waitForEvent( "stopped", 2000 );
				var threadId = stopped.body.threadId;

				var frame = getTopFrame( threadId );
				// throws if the session scope is not listed
				getScopeByName( frame.id, "session" );

				dap.continueThread( threadId );
				var result = waitForHttpComplete();

				expect( hasSessionCookies( result.headers ) ).toBeTrue( "cfid/cftoken expected. Got: #serializeJSON( result.headers )#" );
			} );

			it( title="every frame of the stack lists the session scope", body=function() {
				dap.setBreakpoints( variables.targetFile, [ lines.debugLine ] );
				triggerArtifact( "sessionScopeLazy/index.cfm" );

				var stopped = dap.waitForEvent( "stopped", 2000 );
				var threadId = stopped.body.threadId;

				var frames = dap.stackTrace( threadId ).body.stackFrames;
				expect( arrayLen( frames ) ).toBeGT( 1, "a caller frame is needed" );

				// callers first: they share the session of the root frame, which must not depend on the top frame having been asked
				for ( var i = arrayLen( frames ); i >= 1; i-- ) {
					getScopeByName( frames[ i ].id, "session" );
				}

				dap.continueThread( threadId );
				var result = waitForHttpComplete();

				expect( hasSessionCookies( result.headers ) ).toBeTrue( "cfid/cftoken expected. Got: #serializeJSON( result.headers )#" );
			} );

		} );
	}

	private boolean function hasSessionCookies( required struct headers ) {
		var json = lCase( serializeJSON( arguments.headers ) );
		return json contains "cfid=" || json contains "cftoken=";
	}
}
