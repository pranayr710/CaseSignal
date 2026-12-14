import { LightningElement, api } from 'lwc';
import dashboard from '@salesforce/apex/CaseSignalController.dashboardPage';
import reviseCase from '@salesforce/apex/CaseSignalController.reviseCase';
import acknowledge from '@salesforce/apex/CaseSignalController.acknowledge';
import LightningPrompt from 'lightning/prompt';
import incident from '@salesforce/apex/CaseSignalController.incident';
import decide from '@salesforce/apex/CaseSignalController.decide';
import resolve from '@salesforce/apex/CaseSignalController.resolve';
import complete from '@salesforce/apex/CaseSignalController.complete';
import ingestCases from '@salesforce/apex/CaseSignalController.ingestCases';

export default class CaseSignalConsole extends LightningElement {
    @api recordId;
    incidents = [];
    buckets = [];
    followUps = [];
    selected;
    busy = false;
    error = '';
    notice = '';
    offset = 0;
    hasMore = false;

    connectedCallback() { this.refresh(); }
    get hasIncidents() { return this.incidents.length > 0; }
    get hasFollowUps() { return this.followUps.length > 0; }
    get isResolved() { return this.selected?.status === 'RESOLVED'; }
    get cannotResolve() { return this.busy || !this.selected?.canResolve; }
    get noPrevious() { return this.busy || this.offset === 0; }
    get noNext() { return this.busy || !this.hasMore; }
    get canIngest() { return Boolean(this.recordId); }

    async perform(work) {
        if (this.busy) return;
        this.busy = true;
        this.error = '';
        try { await work(); }
        catch (error) { this.error = error?.body?.message || error.message || 'Unable to complete the action.'; }
        finally { this.busy = false; }
    }

    async loadDashboard() {
        const data = JSON.parse(await dashboard({offset:this.offset}));
        this.hasMore = Boolean(data.hasMore);
        if(data.timelineTruncated)this.notice='Timeline shows the first 500 workspace cases that you can access. Use the Java console for the complete timeline.';
        this.incidents = data.incidents || [];
        this.followUps = data.followUps || [];
        const peak = Math.max(1, ...(data.buckets || []).map(b => b.total));
        this.buckets = (data.buckets || []).map(b => ({ ...b,
            time: new Date(b.start).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' }),
            barStyle: `height:${Math.max(3, b.total / peak * 88)}px`,
            label: `${b.total} cases at ${b.start}`
        }));
    }

    refresh() { return this.perform(() => this.loadDashboard()); }
    previousPage() { return this.perform(async()=>{this.offset=Math.max(0,this.offset-20);await this.loadDashboard();}); }
    nextPage() { return this.perform(async()=>{this.offset+=20;await this.loadDashboard();}); }
    async loadIncident(id) {
        const data = JSON.parse(await incident({ incidentId: id }));
        this.selected = { ...data, links: (data.links || []).map(link => ({ ...link,
            pending: link.status === 'SUGGESTED' || link.needsReview,
            evidence: (link.reasons || []).map(reason => `${reason.kind}: ${reason.detail}`).join(' · ')
        })) };
    }

    openIncident(event) { return this.perform(() => this.loadIncident(event.currentTarget.dataset.id)); }
    confirmLink(event) { return this.review(event.currentTarget.dataset.id, true); }
    rejectLink(event) { return this.review(event.currentTarget.dataset.id, false); }
    review(caseId, confirm) {
        return this.perform(async () => {
            const link=this.selected.links.find(item=>item.caseId===caseId);
            await decide({ incidentId: this.selected.incidentId, caseId, confirm,expectedRevision:link.revision });
            await this.loadIncident(this.selected.incidentId);
            await this.loadDashboard();
        });
    }
    resolveIncident() {
        return this.perform(async () => {
            await resolve({ incidentId: this.selected.incidentId });
            await this.loadIncident(this.selected.incidentId);
            await this.loadDashboard();
            this.notice = 'Incident resolved. Follow up with confirmed customers below.';
        });
    }
    completeFollowUp(event) {
        const followUpId = event.currentTarget.dataset.id;
        return this.perform(async () => {
            await complete({ followUpId });
            await this.loadDashboard();
            this.notice = 'Customer response recorded as complete.';
        });
    }
    acknowledgeLink(event) {
        const recordId=event.currentTarget.dataset.id;
        return this.perform(async()=>{const note=await LightningPrompt.open({label:'Review changed evidence',message:'Explain why the existing decision still applies (at least 8 characters).'});if(note===null)return;if(note.trim().length<8)throw new Error('Enter a review note of at least 8 characters.');const link=this.selected.links.find(item=>item.caseId===recordId);await acknowledge({incidentId:this.selected.incidentId,recordId,expectedRevision:link.revision,note});await this.loadIncident(this.selected.incidentId);await this.loadDashboard();});
    }
    reviseCurrentCase() {
        return this.perform(async()=>{const revision=await LightningPrompt.open({label:'Submit a versioned Case update',message:'Enter the current CaseSignal revision shown beside the linked Case.'});if(revision===null)return;const expectedRevision=Number(revision);if(!Number.isInteger(expectedRevision)||expectedRevision<1)throw new Error('Enter a positive revision number.');const note=await LightningPrompt.open({label:'Reason for update',message:'Explain the change in at least 8 characters.'});if(note===null)return;await reviseCase({recordId:this.recordId,expectedRevision,note});this.notice='Latest accessible Case fields submitted as a revision. Changed links may need review.';if(this.selected)await this.loadIncident(this.selected.incidentId);await this.loadDashboard();});
    }
    ingestCurrentCase() {
        return this.perform(async () => {
            const result = JSON.parse(await ingestCases({ caseIds: [this.recordId] }));
            this.notice = `Submitted: ${result.ingested} new, ${result.duplicates} duplicate, ${result.conflicts} conflicting.`;
            await this.loadDashboard();
        });
    }
}
