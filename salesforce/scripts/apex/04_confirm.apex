// Callouts only: confirm every suggested link of the run's incident with its current revision.
__COMMON__
Map<String,Object> d = (Map<String,Object>) JSON.deserializeUntyped(CaseSignalController.dashboard());
Integer confirmedNow = 0;
for (Object raw : (List<Object>) d.get('incidents')) {
    String incidentId = (String) ((Map<String,Object>) raw).get('incidentId');
    Map<String,Object> detail = (Map<String,Object>) JSON.deserializeUntyped(CaseSignalController.incident(incidentId));
    for (Object l : (List<Object>) detail.get('links')) {
        Map<String,Object> link = (Map<String,Object>) l;
        String cid = (String) link.get('caseId');
        if (!matching.contains(cid) || String.valueOf(link.get('status')) != 'SUGGESTED') continue;
        Integer revision = Integer.valueOf(String.valueOf(link.get('revision')));
        Map<String,Object> res = (Map<String,Object>) JSON.deserializeUntyped(CaseSignalController.decide(incidentId, (Id) cid, true, revision));
        if (String.valueOf(res.get('status')) == 'CONFIRMED') confirmedNow++;
    }
}
System.debug('CSLIVE|confirm|confirmedNow=' + confirmedNow);
