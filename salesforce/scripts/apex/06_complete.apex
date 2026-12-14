// Callouts only: complete one customer follow-up that belongs to the run.
__COMMON__
Map<String,Object> d = (Map<String,Object>) JSON.deserializeUntyped(CaseSignalController.dashboard());
Integer open = 0; String target = null;
for (Object raw : (List<Object>) d.get('followUps')) {
    Map<String,Object> f = (Map<String,Object>) raw; Boolean ours = true;
    for (Object cid : (List<Object>) f.get('caseIds')) if (!matching.contains((String) cid)) ours = false;
    if (ours) { open++; if (target == null) target = (String) f.get('followUpId'); }
}
Map<String,Object> res = (Map<String,Object>) JSON.deserializeUntyped(CaseSignalController.complete(target));
System.debug('CSLIVE|complete|openBefore=' + open + '|status=' + res.get('status') + '|completedByIsSet=' + (res.get('completedBy') != null));
