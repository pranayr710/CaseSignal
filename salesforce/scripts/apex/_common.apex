String run = '__RUN__';
List<Case> runCases = [SELECT Id, CaseSignal_Error_Code__c FROM Case WHERE Subject LIKE :('CSLIVE ' + run + ' %') ORDER BY CreatedDate, Id];
List<Id> allIds = new List<Id>(); Set<String> matching = new Set<String>(); String unrelated = null;
for (Case c : runCases) { allIds.add(c.Id); if (c.CaseSignal_Error_Code__c == 'PAY-402') unrelated = String.valueOf(c.Id); else matching.add(String.valueOf(c.Id)); }
System.debug('CSLIVE|runCases|' + runCases.size() + '|matching|' + matching.size() + '|unrelated|' + (unrelated != null));
