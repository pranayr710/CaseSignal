/** Development adapter. The Java service owns incidents; no Salesforce Cases are closed here. */
public with sharing class CaseSignalController {
    @AuraEnabled
    public static String dashboard() {
        return dashboardPage(0);
    }

    @AuraEnabled
    public static String dashboardPage(Integer offset) {
        requireOperator();
        if (offset == null) offset = 0;
        if (offset < 0 || offset > 100000) throw handled('Invalid page.');
        Map<String,Object> page = callApi('GET', '/incidents?limit=20&offset=' + offset, null);
        List<Object> investigations = new List<Object>();
        for (Object raw : rows(page, 'incidents')) {
            Map<String,Object> summary = (Map<String,Object>) raw;
            Map<String,Object> detail = scopedIncident((String) summary.get('incidentId'), false);
            if (!rows(detail,'links').isEmpty()) {
                detail.remove('links'); detail.remove('followUps');
                investigations.add(detail);
            }
        }
        Map<String,Object> casePage = callApi('GET','/cases?limit=500',null);
        List<Object> cases = rows(casePage,'cases');
        Set<Id> visible = visibleCases(cases,'caseId');
        Map<Long,Integer> counts = new Map<Long,Integer>();
        for(Object raw : cases) {
            Map<String,Object> item=(Map<String,Object>)raw;
            Id id=caseId(item.get('caseId'));
            if(id==null || !visible.contains(id)) continue;
            DateTime received=(DateTime)JSON.deserialize(JSON.serialize(item.get('createdAt')),DateTime.class);
            Long bucket=(received.getTime()/300000)*300000;
            counts.put(bucket,(counts.containsKey(bucket)?counts.get(bucket):0)+1);
        }
        List<Long> times=new List<Long>(counts.keySet());times.sort();
        List<Object> buckets=new List<Object>();
        for(Long bucketTime:times)buckets.add(new Map<String,Object>{'start'=>DateTime.newInstance(bucketTime).formatGmt('yyyy-MM-dd\'T\'HH:mm:ss.SSS\'Z\''),'total'=>counts.get(bucketTime)});
        List<Object> responses=rows(callApi('GET','/followups?status=OPEN&limit=500',null),'followUps');
        return JSON.serialize(new Map<String, Object>{
            'incidents' => investigations,
            'buckets' => buckets,
            'followUps' => scopedResponses(responses),
            'hasMore' => page.get('hasMore'),
            'offset' => offset,
            'timelineTruncated' => casePage.get('hasMore')
        });
    }

    @AuraEnabled
    public static String incident(String incidentId) {
        requireOperator();
        Map<String,Object> result=scopedIncident(incidentId, false);
        if(rows(result,'links').isEmpty())throw handled('No accessible Cases support this incident.');
        return JSON.serialize(result);
    }

    @AuraEnabled
    public static String decide(String incidentId, Id caseId, Boolean confirm, Integer expectedRevision) {
        requireOperator();
        // Check record access as well as the operator permission before linking a real Case.
        List<Case> visibleCases = [SELECT Id FROM Case WHERE Id = :caseId WITH USER_MODE];
        if (visibleCases.isEmpty() || confirm == null) {
            throw handled('Choose an accessible Case and a review decision.');
        }
        if(expectedRevision==null || expectedRevision<1)throw handled('Refresh and review the current Case revision.');
        Map<String,Object> decision=agent();decision.put('expectedRevision',expectedRevision);
        return JSON.serialize(callApi('POST', '/incidents/' + safeSegment(incidentId)
            + '/links/' + safeSegment(String.valueOf(caseId)) + (confirm ? '/confirm' : '/reject'), decision));
    }

    @AuraEnabled
    public static String resolve(String incidentId) {
        requireOperator();
        scopedIncident(incidentId,true);
        callApi('POST', '/incidents/' + safeSegment(incidentId) + '/resolve', agent());
        return JSON.serialize(scopedIncident(incidentId,false));
    }

    @AuraEnabled
    public static String complete(String followUpId) {
        requireOperator();
        Map<String,Object> response=callApi('GET','/followups/'+safeSegment(followUpId),null);
        if(scopedResponses(new List<Object>{response}).isEmpty()) throw handled('All Cases for this customer response must be accessible.');
        return JSON.serialize(callApi('POST', '/followups/' + safeSegment(followUpId) + '/complete', agent()));
    }

    @AuraEnabled
    public static String reviseCase(Id recordId, Integer expectedRevision, String note) {
        requireOperator();
        if(expectedRevision==null || expectedRevision<1 || String.isBlank(note) || note.length()<8)throw handled('Provide the expected revision and a review note of at least eight characters.');
        List<Case> records=[SELECT Id,ContactId,AccountId,Subject,Description,CreatedDate,CaseSignal_Product__c,CaseSignal_Error_Code__c,CaseSignal_Provider__c FROM Case WHERE Id=:recordId WITH USER_MODE];
        if(records.isEmpty())throw handled('Choose an accessible Case.');
        Map<String,Object> current=callApi('GET','/cases/'+safeSegment(String.valueOf(recordId)),null);
        Case item=records[0];
        // Preserve the service's stable identity even if the CRM Contact changes later.
        current.put('product',item.CaseSignal_Product__c);current.put('errorCode',item.CaseSignal_Error_Code__c);
        current.put('provider',item.CaseSignal_Provider__c);current.put('subject',item.Subject);
        current.put('description',item.Description==null?'':item.Description);
        return JSON.serialize(callApi('POST','/cases/'+safeSegment(String.valueOf(recordId))+'/revisions',new Map<String,Object>{'case'=>current,'expectedRevision'=>expectedRevision,'note'=>note}));
    }

    @AuraEnabled
    public static String acknowledge(String incidentId, Id recordId, Integer expectedRevision, String note) {
        requireOperator();
        List<Case> records=[SELECT Id FROM Case WHERE Id=:recordId WITH USER_MODE];
        if(records.isEmpty())throw handled('Choose an accessible Case.');
        callApi('POST','/incidents/'+safeSegment(incidentId)+'/links/'+safeSegment(String.valueOf(recordId))+'/acknowledge',new Map<String,Object>{'expectedRevision'=>expectedRevision,'note'=>note});
        return JSON.serialize(scopedIncident(incidentId,false));
    }

    private static List<Object> rows(Map<String,Object> data,String key) {
        return data.get(key) instanceof List<Object> ? (List<Object>)data.get(key) : new List<Object>();
    }
    private static Id caseId(Object value) {
        if(!(value instanceof String))return null;
        String text=(String)value;
        if(!Pattern.matches('(?:[A-Za-z0-9]{15}|[A-Za-z0-9]{18})',text))return null;
        try {Id id=(Id)text;return id.getSObjectType()==Case.SObjectType?id:null;}catch(Exception error){return null;}
    }
    private static Set<Id> visibleCases(List<Object> records,String field) {
        Set<Id> ids=new Set<Id>();
        for(Object raw:records){Id id=caseId(((Map<String,Object>)raw).get(field));if(id!=null)ids.add(id);}
        Set<Id> visible=new Set<Id>();
        if(!ids.isEmpty())for(Case item:[SELECT Id FROM Case WHERE Id IN :ids WITH USER_MODE])visible.add(item.Id);
        return visible;
    }
    private static List<Object> scopedResponses(List<Object> responses) {
        List<Object> identifiers=new List<Object>();
        for(Object raw:responses)for(Object value:rows((Map<String,Object>)raw,'caseIds'))identifiers.add(new Map<String,Object>{'caseId'=>value});
        Set<Id> visible=visibleCases(identifiers,'caseId');List<Object> result=new List<Object>();
        for(Object raw:responses){List<Object> ids=rows((Map<String,Object>)raw,'caseIds');Boolean allowed=!ids.isEmpty();for(Object value:ids){Id id=caseId(value);if(id==null || !visible.contains(id))allowed=false;}if(allowed)result.add(raw);}
        return result;
    }
    private static Map<String,Object> scopedIncident(String identifier,Boolean requireAll) {
        Map<String,Object> detail=callApi('GET','/incidents/'+safeSegment(identifier),null);
        List<Object> links=rows(detail,'links');Set<Id> visible=visibleCases(links,'caseId');List<Object> scoped=new List<Object>();
        Integer suggested=0,confirmed=0,rejected=0;Boolean flagged=false;
        List<Object> pending=new List<Object>(),individual=new List<Object>();
        for(Object raw:links){Map<String,Object> link=(Map<String,Object>)raw;Id id=caseId(link.get('caseId'));if(id==null || !visible.contains(id)){if(requireAll)throw handled('Resolve requires access to every supporting Case.');continue;}scoped.add(link);String status=(String)link.get('status');if(status=='SUGGESTED'){suggested++;pending.add(link.get('caseId'));}if(status=='CONFIRMED')confirmed++;if(status=='REJECTED'){rejected++;individual.add(link.get('caseId'));}if(link.get('needsReview')==true)flagged=true;}
        detail.put('links',scoped);detail.put('suggested',suggested);detail.put('confirmed',confirmed);detail.put('rejected',rejected);
        detail.put('pendingReview',pending);detail.put('needsIndividualAttention',individual);detail.put('canResolve',scoped.size()==links.size() && !links.isEmpty() && !flagged && detail.get('status')=='OPEN');
        detail.put('followUps',scopedResponses(rows(detail,'followUps')));
        return detail;
    }

    @AuraEnabled
    public static String ingestCases(List<Id> caseIds) {
        requireOperator();
        if (caseIds == null || caseIds.isEmpty() || caseIds.size() > 50) {
            throw handled('Select between 1 and 50 Cases.');
        }
        Set<Id> uniqueIds = new Set<Id>(caseIds);
        List<Case> records = [SELECT Id, ContactId, AccountId, Subject, Description, CreatedDate,
            CaseSignal_Product__c, CaseSignal_Error_Code__c, CaseSignal_Provider__c FROM Case
            WHERE Id IN :uniqueIds WITH USER_MODE];
        if (records.size() != uniqueIds.size()) {
            throw handled('One or more Cases are unavailable. Nothing was submitted.');
        }
        List<Object> payload = new List<Object>();
        for (Case item : records) {
            if (String.isBlank(item.CaseSignal_Product__c) || String.isBlank(item.Subject)) {
                throw handled('Set the subject and CaseSignal product on every selected Case first.');
            }
            payload.add(new Map<String, Object>{
                'caseId' => String.valueOf(item.Id),
                'customerId' => String.valueOf(item.ContactId != null ? item.ContactId :
                    (item.AccountId != null ? item.AccountId : item.Id)),
                'product' => item.CaseSignal_Product__c,
                'errorCode' => item.CaseSignal_Error_Code__c,
                'provider' => item.CaseSignal_Provider__c,
                'subject' => item.Subject == null ? '' : item.Subject,
                'description' => item.Description == null ? '' : item.Description,
                'createdAt' => item.CreatedDate.formatGmt('yyyy-MM-dd\'T\'HH:mm:ss.SSS\'Z\''),
                'channel' => 'salesforce'
            });
        }
        return JSON.serialize(callApi('POST', '/cases', new Map<String, Object>{'cases' => payload}));
    }

    private static void requireOperator() {
        if (!FeatureManagement.checkPermission('CaseSignal_Operator')) {
            throw handled('The CaseSignal Operator permission is required.');
        }
    }

    private static Map<String, Object> agent() {
        return new Map<String, Object>{'agent' => UserInfo.getUserId()};
    }

    private static String safeSegment(String value) {
        if (String.isBlank(value) || !Pattern.matches('[A-Za-z0-9_-]{1,200}', value)) {
            throw handled('Invalid CaseSignal identifier.');
        }
        return value;
    }

    private static Map<String, Object> callApi(String method, String path, Map<String, Object> body) {
        HttpRequest request = new HttpRequest();
        request.setEndpoint('callout:CaseSignal/api' + path);
        request.setMethod(method);
        request.setTimeout(120000);
        request.setHeader('Accept', 'application/json');
        request.setHeader('X-CaseSignal-Actor',UserInfo.getUserId());
        if (body != null) {
            request.setHeader('Content-Type', 'application/json');
            request.setBody(JSON.serialize(body));
        }
        HttpResponse response;
        try { response = new Http().send(request); }
        catch (CalloutException ex) { throw handled('CaseSignal is unavailable. Check the Named Credential and service.'); }
        if (response.getStatusCode() < 200 || response.getStatusCode() >= 300) {
            throw handled('CaseSignal returned HTTP ' + response.getStatusCode() + '. Refresh before retrying.');
        }
        try { return (Map<String, Object>) JSON.deserializeUntyped(response.getBody()); }
        catch (Exception ex) { throw handled('CaseSignal returned an invalid response.'); }
    }

    private static AuraHandledException handled(String message) {
        AuraHandledException error = new AuraHandledException(message);
        error.setMessage(message);
        return error;
    }
}
