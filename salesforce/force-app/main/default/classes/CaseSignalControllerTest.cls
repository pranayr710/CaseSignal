@IsTest
private class CaseSignalControllerTest {
    private class MockService implements HttpCalloutMock {
        private Integer status;
        MockService(Integer code) { status = code; }
        public HttpResponse respond(HttpRequest request) {
            System.assert(request.getEndpoint().startsWith('callout:CaseSignal/api/'));
            HttpResponse response = new HttpResponse();
            response.setStatusCode(status);
            response.setBody('{"incidents":[],"buckets":[],"followUps":[],"status":"RESOLVED"}');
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
        Test.setMock(HttpCalloutMock.class, new MockService(200));
        System.runAs(operator()) {
            Test.startTest();
            System.assert(CaseSignalController.dashboard().contains('incidents'));
            System.assert(CaseSignalController.incident('INC-1').contains('RESOLVED'));
            System.assert(CaseSignalController.resolve('INC-1').contains('RESOLVED'));
            System.assert(CaseSignalController.complete('FU-INC-1-C1').contains('RESOLVED'));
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
            Test.setMock(HttpCalloutMock.class, new MockService(200));
            Test.startTest();
            CaseSignalController.ingestCases(new List<Id>{record.Id});
            CaseSignalController.decide('INC-1', record.Id, true);
            Test.stopTest();
        }
    }
}
