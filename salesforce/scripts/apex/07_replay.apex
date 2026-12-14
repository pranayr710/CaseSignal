// Callouts only: submit the same Cases again; nothing may be duplicated or reopened.
__COMMON__
Map<String,Object> r = (Map<String,Object>) JSON.deserializeUntyped(CaseSignalController.ingestCases(allIds));
System.debug('CSLIVE|replay|received=' + r.get('received') + '|ingested=' + r.get('ingested') + '|duplicates=' + r.get('duplicates') + '|conflicts=' + r.get('conflicts') + '|newIncidents=' + r.get('newIncidents') + '|newSuggestions=' + r.get('newSuggestions') + '|newFollowUps=' + r.get('newFollowUps'));
Map<String,Object> d = (Map<String,Object>) JSON.deserializeUntyped(CaseSignalController.dashboard());
Integer runOpen = 0;
for (Object raw : (List<Object>) d.get('followUps')) {
    Boolean ours = true;
    for (Object cid : (List<Object>) ((Map<String,Object>) raw).get('caseIds')) if (!matching.contains((String) cid)) ours = false;
    if (ours) runOpen++;
}
for (Object raw : (List<Object>) d.get('incidents')) {
    Map<String,Object> detail = (Map<String,Object>) JSON.deserializeUntyped(CaseSignalController.incident((String) ((Map<String,Object>) raw).get('incidentId')));
    Integer ofRun = 0;
    for (Object l : (List<Object>) detail.get('links')) if (matching.contains((String) ((Map<String,Object>) l).get('caseId'))) ofRun++;
    if (ofRun > 0) System.debug('CSLIVE|afterReplay|status=' + detail.get('status') + '|runLinks=' + ofRun + '|confirmed=' + detail.get('confirmed') + '|suggested=' + detail.get('suggested'));
}
System.debug('CSLIVE|afterReplay|dashboardIncidents=' + ((List<Object>) d.get('incidents')).size() + '|runOpenFollowUps=' + runOpen);
