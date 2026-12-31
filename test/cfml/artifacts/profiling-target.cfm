<cfscript>
value = 1;
value = value + 1;
value = value * 2;
sourceQuery = queryNew( "value", "integer" );
queryAddRow( sourceQuery, 1 );
querySetCell( sourceQuery, "value", 7, 1 );
sleep( 100 );
queryResult = queryExecute( "SELECT value FROM sourceQuery", [], { dbtype = "query" } );
writeOutput( queryResult.value[ 1 ] );
</cfscript>