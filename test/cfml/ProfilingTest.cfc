/**
 * Tests opt-in native profiling without disrupting normal debugging.
 */
component extends="org.lucee.cfml.test.LuceeTestCase" labels="dap"
{

	include "DapTestCase.cfm";

	variables.targetFile = "";
	variables.captureId = "";

	function run( testResults, testBox )
	{
		variables.targetFile = getArtifactPath( "profiling-target.cfm" );
		describe( "Native profiling", function() {

			beforeEach( function()
			{
				setupDap();
				variables.captureId = "";
			} );

			afterEach( function()
			{
				try
				{
					clearBreakpoints( variables.targetFile );
				} catch ( any e )
				{

				}

				for ( var threadId in dap.getSuspendedThreadIds() )
				{
					try
					{
						dap.continueThread( threadId );
					} catch ( any e )
					{

					}
				}

				try
				{
					waitForHttpComplete( 5000 );
				} catch ( any e )
				{

				}

				if ( len( variables.captureId ) )
				{
					try
					{
						dap.profileStop( variables.captureId );
					} catch ( any e )
					{

					}
				}

				teardownDap();
			} );

			it( title="profiling is opt-in and excludes requests that started before capture", body=function()
			{
				triggerArtifact( "profiling-target.cfm" );
				waitForHttpComplete();

				var started = dap.profileStart();
				variables.captureId = started.body.captureId;
				var correlationId = createUUID();
				var response = dap.profileSnapshot( variables.captureId, correlationId );
				var profileEvent = dap.waitForEvent( "lucee/profile", 2000 );

				expect( response.success ).toBeTrue();
				expect( profileEvent.body.correlationId ).toBe( correlationId );
				expect( profileEvent.body.requests.len() ).toBe( 0 );
			}, skip=notNativeMode() );

			it( title="completed request spans are sent only after a snapshot is requested", body=function()
			{
				var started = dap.profileStart();
				variables.captureId = started.body.captureId;

				triggerArtifact( "profiling-target.cfm" );
				waitForHttpComplete();

				expect( dap.hasEvent( "lucee/profile" ) ).toBeFalse( "Profiles must not be sent before a snapshot request" );

				var correlationId = createUUID();
				var response = dap.profileSnapshot( variables.captureId, correlationId );
				var profileEvent = dap.waitForEvent( "lucee/profile", 2000 );
				expect( response.success ).toBeTrue();
				expect( profileEvent.body.correlationId ).toBe( correlationId );
				expect( profileEvent.body.requests.len() ).toBeGTE( 1 );

				var foundSourceSpan = false;
				for ( var requestProfile in profileEvent.body.requests )
				{
					for ( var line in requestProfile.lines )
					{
						if ( line.source.path == variables.targetFile )
						{
							foundSourceSpan = true;
							expect( line.startLine ).toBeLTE( line.endLine );
							expect( line.count ).toBeGTE( 1 );
							expect( line.durationNanos ).toBeGTE( 0 );
						}
					}
				}
				expect( foundSourceSpan ).toBeTrue( "A completed profile should include source spans for the target template" );
				expect( dap.hasEvent( "lucee/profile" ) ).toBeFalse( "One snapshot request must produce exactly one profile event" );

				var secondCorrelationId = createUUID();
				var secondResponse = dap.profileSnapshot( variables.captureId, secondCorrelationId );
				var secondProfileEvent = dap.waitForEvent( "lucee/profile", 2000 );
				expect( secondResponse.success ).toBeTrue();
				expect( secondProfileEvent.body.correlationId ).toBe( secondCorrelationId );
				expect( secondProfileEvent.body.requests.len() ).toBe( profileEvent.body.requests.len() );
			}, skip=notNativeMode() );

			it( title="query timing, SQL, and source location are captured", body=function()
			{
				var started = dap.profileStart();
				variables.captureId = started.body.captureId;
				triggerArtifact( "profiling-target.cfm" );
				waitForHttpComplete();

				var correlationId = createUUID();
				var response = dap.profileSnapshot( variables.captureId, correlationId );
				var profileEvent = dap.waitForEvent( "lucee/profile", 2000 );
				var foundQuery = false;
				for ( var requestProfile in profileEvent.body.requests )
				{
					for ( var queryProfile in requestProfile.queries )
					{
						if ( queryProfile.source.path == variables.targetFile )
						{
							foundQuery = true;
							expect( queryProfile.durationNanos ).toBeGTE( 0 );
							expect( findNoCase( "SELECT value FROM sourceQuery", queryProfile.sql ) ).toBeGTE( 1 );
							if ( !isNull( queryProfile.line ) )
							{
								expect( queryProfile.line ).toBeGTE( 1 );
							}
						}
					}
				}
				expect( response.success ).toBeTrue();
				expect( profileEvent.body.correlationId ).toBe( correlationId );
				expect( foundQuery ).toBeTrue( "The query profile should identify the target template" );
			}, skip=notNativeMode() );

			it( title="concurrent query requests remain separate", body=function()
			{
				var started = dap.profileStart();
				variables.captureId = started.body.captureId;
				var firstRequest = triggerArtifactBackground( "profiling-target.cfm" );
				var secondRequest = triggerArtifactBackground( "profiling-target.cfm" );
				waitForBackgroundComplete( firstRequest, 30000 );
				waitForBackgroundComplete( secondRequest, 30000 );

				var correlationId = createUUID();
				var response = dap.profileSnapshot( variables.captureId, correlationId );
				var profileEvent = dap.waitForEvent( "lucee/profile", 2000 );
				var profiledThreads = {};
				for ( var requestProfile in profileEvent.body.requests )
				{
					for ( var queryProfile in requestProfile.queries )
					{
						if ( queryProfile.source.path == variables.targetFile )
						{
							profiledThreads[ toString( requestProfile.threadId ) ] = true;
							break;
						}
					}
				}
				expect( response.success ).toBeTrue();
				expect( profileEvent.body.correlationId ).toBe( correlationId );
				expect( structCount( profiledThreads ) ).toBe( 2 );
			}, skip=notNativeMode() );

			it( title="repeated starts and invalid capture IDs return DAP errors", body=function()
			{
				var started = dap.profileStart();
				variables.captureId = started.body.captureId;

				var repeatedStartError = "";
				try
				{
					dap.profileStart();
				} catch ( any e )
				{
					repeatedStartError = e.message;
				}
				expect( repeatedStartError ).toInclude( "already active" );

				var invalidSnapshotError = "";
				try
				{
					dap.profileSnapshot( "invalid-capture", createUUID() );
				} catch ( any e )
				{
					invalidSnapshotError = e.message;
				}
				expect( invalidSnapshotError ).toInclude( "Invalid profiling capture ID" );
				expect( dap.hasEvent( "lucee/profile" ) ).toBeFalse( "Failed snapshots must not emit a profile event" );

				var invalidStopError = "";
				try
				{
					dap.profileStop( "invalid-capture" );
				} catch ( any e )
				{
					invalidStopError = e.message;
				}
				expect( invalidStopError ).toInclude( "Invalid profiling capture ID" );

				var stoppedCaptureId = variables.captureId;
				var stopped = dap.profileStop( stoppedCaptureId );
				variables.captureId = "";
				expect( stopped.success ).toBeTrue();

				var outsideCaptureError = "";
				try
				{
					dap.profileSnapshot( stoppedCaptureId, createUUID() );
				} catch ( any e )
				{
					outsideCaptureError = e.message;
				}
				expect( outsideCaptureError ).toInclude( "No profiling capture is active" );
				expect( dap.hasEvent( "lucee/profile" ) ).toBeFalse( "A snapshot outside an active capture must not emit an event" );
			}, skip=notNativeMode() );

			it( title="profile source paths use configured path transforms", body=function()
			{
				teardownDap();
				var clientPrefix = "/profile-client";
				setupDap( pathTransforms=[ {
					"idePrefix": clientPrefix,
					"serverPrefix": getDirectoryFromPath( variables.targetFile )
				} ] );

				var started = dap.profileStart();
				variables.captureId = started.body.captureId;
				triggerArtifact( "profiling-target.cfm" );
				waitForHttpComplete();

				var response = dap.profileSnapshot( variables.captureId, createUUID() );
				var profileEvent = dap.waitForEvent( "lucee/profile", 2000 );
				var foundTransformedPath = false;
				var foundTransformedQueryPath = false;
				for ( var requestProfile in profileEvent.body.requests )
				{
					for ( var line in requestProfile.lines )
					{
						if ( !isNull( line.source.path ) && left( line.source.path, len( clientPrefix ) ) == clientPrefix )
						{
							foundTransformedPath = true;
							expect( lcase( right( line.source.path, len( "profiling-target.cfm" ) ) ) ).toBe( "profiling-target.cfm" );
						}
					}
					for ( var queryProfile in requestProfile.queries )
					{
						if ( !isNull( queryProfile.source.path ) && left( queryProfile.source.path, len( clientPrefix ) ) == clientPrefix )
						{
							foundTransformedQueryPath = true;
						}
					}
				}
				expect( response.success ).toBeTrue();
				expect( foundTransformedPath ).toBeTrue();
				expect( foundTransformedQueryPath ).toBeTrue();
			}, skip=notNativeMode() );

			it( title="disconnect clears an active capture", body=function()
			{
				var started = dap.profileStart();
				var staleCaptureId = started.body.captureId;
				variables.captureId = staleCaptureId;
				dap.disconnect();
				variables.captureId = "";
				setupDap();

				var snapshotError = "";
				try
				{
					dap.profileSnapshot( staleCaptureId, createUUID() );
				} catch ( any e )
				{
					snapshotError = e.message;
				}
				expect( snapshotError ).toInclude( "No profiling capture is active" );
			}, skip=notNativeMode() );

			it( title="DAP disconnect request clears an active capture", body=function()
			{
				var started = dap.profileStart();
				var staleCaptureId = started.body.captureId;
				variables.captureId = staleCaptureId;
				var disconnected = dap.disconnectRequest();
				variables.captureId = "";
				expect( disconnected.success ).toBeTrue();

				var snapshotError = "";
				try
				{
					dap.profileSnapshot( staleCaptureId, createUUID() );
				} catch ( any e )
				{
					snapshotError = e.message;
				}
				expect( snapshotError ).toInclude( "No profiling capture is active" );
			}, skip=notNativeMode() );

			it( title="agent mode explicitly rejects profiling", body=function()
			{
				var errorMessage = "";
				try {
					dap.profileStart();
				} catch ( any e )
				{
					errorMessage = e.message;
				}
				expect( errorMessage ).toInclude( "native" );
			}, skip=isNativeMode() );

			it( title="profiling preserves breakpoints and stepping", body=function()
			{
				var started = dap.profileStart();
				variables.captureId = started.body.captureId;
				dap.setBreakpoints( variables.targetFile, [ 3 ] );
				triggerArtifact( "profiling-target.cfm" );

				var firstStop = dap.waitForEvent( "stopped", 5000 );
				var threadId = firstStop.body.threadId;
				expect( getTopFrame( threadId ).line ).toBe( 3 );

				dap.stepOver( threadId );
				var stepStop = dap.waitForEvent( "stopped", 5000 );
				expect( stepStop.body.threadId ).toBe( threadId );
				expect( getTopFrame( threadId ).line ).toBe( 4 );

				dap.continueThread( threadId );
				waitForHttpComplete();
				var correlationId = createUUID();
				var response = dap.profileSnapshot( variables.captureId, correlationId );
				var profileEvent = dap.waitForEvent( "lucee/profile", 2000 );
				expect( response.success ).toBeTrue();
				expect( profileEvent.body.correlationId ).toBe( correlationId );
				expect( profileEvent.body.requests.len() ).toBeGTE( 1 );
			}, skip=notNativeMode() );

		} );
	}
}