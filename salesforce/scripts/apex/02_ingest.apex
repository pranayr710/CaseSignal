// Callouts only.
__COMMON__
Map<String,Object> r = (Map<String,Object>) JSON.deserializeUntyped(CaseSignalController.ingestCases(allIds));
System.debug('CSLIVE|ingest|received=' + r.get('received') + '|ingested=' + r.get('ingested') + '|duplicates=' + r.get('duplicates') + '|conflicts=' + r.get('conflicts') + '|newIncidents=' + r.get('newIncidents') + '|newSuggestions=' + r.get('newSuggestions') + '|newFollowUps=' + r.get('newFollowUps'));
