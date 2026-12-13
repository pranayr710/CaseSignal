/** Development adapter. The Java service owns incidents; no Salesforce Cases are closed here. */
public with sharing class CaseSignalController {
    @AuraEnabled
    public static String dashboard() {
        requireOperator();
        return JSON.serialize(new Map<String, Object>{
            'incidents' => callApi('GET', '/incidents', null).get('incidents'),
            'buckets' => callApi('GET', '/timeline?bucketMinutes=5', null).get('buckets'),
            'followUps' => callApi('GET', '/followups?status=OPEN', null).get('followUps')
        });
    }

    @AuraEnabled
    public static String incident(String incidentId) {
        requireOperator();
        return JSON.serialize(callApi('GET', '/incidents/' + safeSegment(incidentId), null));
    }

    @AuraEnabled
    public static String decide(String incidentId, Id caseId, Boolean confirm) {
        requireOperator();
        // Check record access as well as the operator permission before linking a real Case.
        List<Case> visibleCases = [SELECT Id FROM Case WHERE Id = :caseId WITH USER_MODE];
        if (visibleCases.isEmpty() || confirm == null) {
            throw handled('Choose an accessible Case and a review decision.');
        }
        return JSON.serialize(callApi('POST', '/incidents/' + safeSegment(incidentId)
            + '/links/' + safeSegment(String.valueOf(caseId)) + (confirm ? '/confirm' : '/reject'), agent()));
    }

    @AuraEnabled
    public static String resolve(String incidentId) {
        requireOperator();
        return JSON.serialize(callApi('POST', '/incidents/' + safeSegment(incidentId) + '/resolve', agent()));
    }

    @AuraEnabled
    public static String complete(String followUpId) {
        requireOperator();
        return JSON.serialize(callApi('POST', '/followups/' + safeSegment(followUpId) + '/complete', agent()));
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
        request.setTimeout(20000);
        request.setHeader('Accept', 'application/json');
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
