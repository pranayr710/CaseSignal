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
    private static void permitOperator() {
        PermissionSet permission = [SELECT Id FROM PermissionSet WHERE Name = 'CaseSignal_Operator' LIMIT 1];
        insert new PermissionSetAssignment(AssigneeId = UserInfo.getUserId(), PermissionSetId = permission.Id);
    }
    @IsTest static void readsAndActionsUseNamedCredential() {
        permitOperator();
        Test.setMock(HttpCalloutMock.class, new MockService(200));
        System.runAs(new User(Id = UserInfo.getUserId())) {
            Test.startTest();
            System.assert(CaseSignalController.dashboard().contains('incidents'));
            System.assert(CaseSignalController.incident('INC-1').contains('RESOLVED'));
            System.assert(CaseSignalController.resolve('INC-1').contains('RESOLVED'));
            System.assert(CaseSignalController.complete('FU-INC-1-C1').contains('RESOLVED'));
            Test.stopTest();
        }
    }
    @IsTest static void rejectsTraversalBeforeCallout() {
        permitOperator();
        System.runAs(new User(Id = UserInfo.getUserId())) {
            try { CaseSignalController.incident('../cases'); System.assert(false, 'Expected validation'); }
            catch (AuraHandledException ex) { System.assert(ex.getMessage().contains('Invalid')); }
        }
    }
    @IsTest static void reportsServiceFailure() {
        permitOperator();
        Test.setMock(HttpCalloutMock.class, new MockService(503));
        System.runAs(new User(Id = UserInfo.getUserId())) {
            try { CaseSignalController.dashboard(); System.assert(false, 'Expected service failure'); }
            catch (AuraHandledException ex) { System.assert(ex.getMessage().contains('503')); }
        }
    }
    @IsTest static void ingestionUsesRealCaseIdentity() {
        permitOperator();
        System.runAs(new User(Id = UserInfo.getUserId())) {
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
