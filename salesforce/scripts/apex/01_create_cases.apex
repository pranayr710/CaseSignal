// DML only (no callouts): six matching synthetic Cases and one unrelated card decline, tagged with the run marker.
String run = '__RUN__';
List<Case> rows = new List<Case>();
List<String> codes = new List<String>{'PAY-503','PAY-504','PAY-503','PAY-504','PAY-503','PAY-503'};
for (Integer i = 0; i < 6; i++) {
    rows.add(new Case(Subject = 'CSLIVE ' + run + ' checkout payment step fails', Origin = 'Web',
        Description = 'Synthetic validation case: the payment step returns a gateway error.',
        CaseSignal_Product__c = 'Checkout', CaseSignal_Error_Code__c = codes[i], CaseSignal_Provider__c = 'gateway-a'));
}
rows.add(new Case(Subject = 'CSLIVE ' + run + ' card declined by bank', Origin = 'Web',
    Description = 'Synthetic validation case: issuing bank declined the card.',
    CaseSignal_Product__c = 'Checkout', CaseSignal_Error_Code__c = 'PAY-402', CaseSignal_Provider__c = 'gateway-a'));
insert rows;
System.debug('CSLIVE|created|' + rows.size());
