// Callouts only: dashboard visibility, evidence scoping and the unrelated Case.
__COMMON__
Map<String,Object> d = (Map<String,Object>) JSON.deserializeUntyped(CaseSignalController.dashboard());
List<Object> incidents = (List<Object>) d.get('incidents');
Integer runIncidents = 0;
for (Object raw : incidents) {
    Map<String,Object> inc = (Map<String,Object>) raw;
    Map<String,Object> detail = (Map<String,Object>) JSON.deserializeUntyped(CaseSignalController.incident((String) inc.get('incidentId')));
    Integer linked = 0, ofRun = 0, nonMatching = 0, withEvidence = 0;
    Boolean unrelatedLinked = false;
    for (Object l : (List<Object>) detail.get('links')) {
        Map<String,Object> link = (Map<String,Object>) l; linked++;
        String cid = (String) link.get('caseId');
        if (matching.contains(cid)) ofRun++; else nonMatching++;
        if (cid == unrelated) unrelatedLinked = true;
        if (link.get('reasons') instanceof List<Object> && !((List<Object>) link.get('reasons')).isEmpty() && link.get('case') != null) withEvidence++;
    }
    if (ofRun > 0) runIncidents++;
    System.debug('CSLIVE|incident|status=' + detail.get('status') + '|errorCode=' + detail.get('errorCode') + '|visibleLinks=' + linked + '|runMatching=' + ofRun + '|otherLinks=' + nonMatching + '|withEvidence=' + withEvidence + '|unrelatedLinked=' + unrelatedLinked + '|suggested=' + detail.get('suggested') + '|confirmed=' + detail.get('confirmed') + '|canResolve=' + detail.get('canResolve'));
}
System.debug('CSLIVE|dashboard|incidents=' + incidents.size() + '|runIncidents=' + runIncidents + '|openFollowUps=' + ((List<Object>) d.get('followUps')).size());
