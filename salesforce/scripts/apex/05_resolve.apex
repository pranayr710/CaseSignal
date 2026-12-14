// Callouts only: resolve the run's incident.
__COMMON__
Map<String,Object> d = (Map<String,Object>) JSON.deserializeUntyped(CaseSignalController.dashboard());
for (Object raw : (List<Object>) d.get('incidents')) {
    String incidentId = (String) ((Map<String,Object>) raw).get('incidentId');
    Map<String,Object> detail = (Map<String,Object>) JSON.deserializeUntyped(CaseSignalController.incident(incidentId));
    Boolean ours = false;
    for (Object l : (List<Object>) detail.get('links')) if (matching.contains((String) ((Map<String,Object>) l).get('caseId'))) ours = true;
    if (!ours) continue;
    Map<String,Object> res = (Map<String,Object>) JSON.deserializeUntyped(CaseSignalController.resolve(incidentId));
    System.debug('CSLIVE|resolve|status=' + res.get('status') + '|confirmed=' + res.get('confirmed') + '|followUps=' + ((List<Object>) res.get('followUps')).size());
}
