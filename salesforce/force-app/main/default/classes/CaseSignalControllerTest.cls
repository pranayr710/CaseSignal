@IsTest
private class CaseSignalControllerTest {
    private class MockService implements HttpCalloutMock {
        private Integer status;
        private Id supportId;
        MockService(Integer code) { status = code; }
        MockService(Integer code,Id recordId) {status=code;supportId=recordId;}
        public HttpResponse respond(HttpRequest request) {
            System.assert(request.getEndpoint().startsWith('callout:CaseSignal/api/'));
            System.assertEquals(UserInfo.getUserId(),request.getHeader('X-CaseSignal-Actor'));
            HttpResponse response = new HttpResponse();
            response.setStatusCode(status);
            Map<String,Object> support=new Map<String,Object>{'caseId'=>String.valueOf(supportId),'customerId'=>'CUSTOMER-TEST','product'=>'Checkout','subject'=>'Test outage','createdAt'=>'2026-03-10T10:02:00Z','revision'=>1};
            Map<String,Object> link=new Map<String,Object>{'caseId'=>String.valueOf(supportId),'status'=>'CONFIRMED','needsReview'=>false,'case'=>support};
            Map<String,Object> followUp=new Map<String,Object>{'followUpId'=>'FU-INC-1-C1','caseIds'=>new List<Object>{String.valueOf(supportId)},'customerId'=>'CUSTOMER-TEST'};
            Map<String,Object> detail=new Map<String,Object>{'incidentId'=>'INC-1','links'=>new List<Object>{link},'followUps'=>new List<Object>{followUp},'status'=>'RESOLVED','title'=>'Test shared failure'};
            String path=request.getEndpoint();
            Object payload=detail;
            if(path.contains('/incidents?'))payload=new Map<String,Object>{'incidents'=>supportId==null?new List<Object>():new List<Object>{new Map<String,Object>{'incidentId'=>'INC-1'}},'hasMore'=>false};
            else if(path.contains('/cases?'))payload=new Map<String,Object>{'cases'=>supportId==null?new List<Object>():new List<Object>{support},'hasMore'=>false};
            else if(path.contains('/followups?'))payload=new Map<String,Object>{'followUps'=>supportId==null?new List<Object>():new List<Object>{followUp}};
            else if(path.contains('/followups/'))payload=followUp;
            else if(path.contains('/cases/'))payload=support;
            response.setBody(JSON.serialize(payload));
            return response;
        }
    }
    @TestSetup static void createOperator() {
        User operator = new User(Alias = 'csagent', LastName = 'CaseSignalTestOperator',
            Email = 'casesignal-test@example.invalid', EmailEncodingKey = 'UTF-8',
            LanguageLocaleKey = 'en_US', LocaleSidKey = 'en_US', TimeZoneSidKey = 'Asia/Kolkata',
            ProfileId = UserInfo.getProfileId(),
            Username = 'casesignal.' + UserInfo.getOrganizationId() + '.' + DateTime.now().getTime() + '@example.invalid');
        insert operator;
        PermissionSet permission = [SELECT Id FROM PermissionSet WHERE Name = 'CaseSignal_Operator' LIMIT 1];
        insert new PermissionSetAssignment(AssigneeId = operator.Id, PermissionSetId = permission.Id);
    }
    private static User operator() {
        return [SELECT Id FROM User WHERE LastName = 'CaseSignalTestOperator'
            AND Email = 'casesignal-test@example.invalid' ORDER BY CreatedDate DESC LIMIT 1];
    }
    @IsTest static void readsAndActionsUseNamedCredential() {
        System.runAs(operator()) {
            Case support=new Case(Subject='Read visibility test',Status='New',Origin='Web',CaseSignal_Product__c='Checkout');insert support;
            Test.setMock(HttpCalloutMock.class,new MockService(200,support.Id));
            Test.startTest();
            System.assert(CaseSignalController.dashboard().contains('incidents'));
            System.assert(CaseSignalController.incident('INC-1').contains('RESOLVED'));
            System.assert(CaseSignalController.resolve('INC-1').contains('RESOLVED'));
            System.assert(CaseSignalController.complete('FU-INC-1-C1').contains('CUSTOMER-TEST'));
            Test.stopTest();
        }
    }
    @IsTest static void rejectsTraversalBeforeCallout() {
        System.runAs(operator()) {
            try { CaseSignalController.incident('../cases'); System.assert(false, 'Expected validation'); }
            catch (AuraHandledException ex) { System.assert(ex.getMessage().contains('Invalid')); }
        }
    }
    @IsTest static void reportsServiceFailure() {
        Test.setMock(HttpCalloutMock.class, new MockService(503));
        System.runAs(operator()) {
            Test.startTest();
            try { CaseSignalController.dashboard(); System.assert(false, 'Expected service failure'); }
            catch (AuraHandledException ex) { System.assert(ex.getMessage().contains('503'), 'Unexpected error: ' + ex.getMessage()); }
            Test.stopTest();
        }
    }
    @IsTest static void ingestionUsesRealCaseIdentity() {
        System.runAs(operator()) {
            Case record = new Case(Subject = 'Checkout failure', Status = 'New', Origin = 'Web',
                CaseSignal_Product__c = 'Checkout', CaseSignal_Error_Code__c = 'PAY-503');
            insert record;
            Test.setMock(HttpCalloutMock.class, new MockService(200,record.Id));
            Test.startTest();
            CaseSignalController.ingestCases(new List<Id>{record.Id});
            CaseSignalController.decide('INC-1', record.Id, true,1);
            CaseSignalController.reviseCase(record.Id,1,'Reviewed latest Case fields');
            CaseSignalController.acknowledge('INC-1',record.Id,1,'Reviewed latest supporting evidence');
            Test.stopTest();
        }
    }
    @IsTest static void hidesNonSalesforceCaseEvidence() {
        Test.setMock(HttpCalloutMock.class,new MockService(200));
        System.runAs(operator()) {
            Test.startTest();
            System.assert(CaseSignalController.dashboard().contains('"incidents":[]'));
            try {CaseSignalController.incident('INC-1');System.assert(false,'Expected filtered evidence');}
            catch(AuraHandledException error){System.assert(error.getMessage().contains('No accessible'));}
            try {CaseSignalController.complete('FU-INC-1-C1');System.assert(false,'Expected inaccessible response');}
            catch(AuraHandledException error){System.assert(error.getMessage().contains('accessible'));}
            Test.stopTest();
        }
    }
}
