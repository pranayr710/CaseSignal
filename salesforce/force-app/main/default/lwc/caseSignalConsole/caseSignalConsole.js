import { LightningElement, api } from 'lwc';
import dashboard from '@salesforce/apex/CaseSignalController.dashboard';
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

    connectedCallback() { this.refresh(); }
    get hasIncidents() { return this.incidents.length > 0; }
    get hasFollowUps() { return this.followUps.length > 0; }
    get isResolved() { return this.selected?.status === 'RESOLVED'; }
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
        const data = JSON.parse(await dashboard());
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
    async loadIncident(id) {
        const data = JSON.parse(await incident({ incidentId: id }));
        this.selected = { ...data, links: (data.links || []).map(link => ({ ...link,
            pending: link.status === 'SUGGESTED',
            evidence: (link.reasons || []).map(reason => `${reason.kind}: ${reason.detail}`).join(' · ')
        })) };
    }

    openIncident(event) { return this.perform(() => this.loadIncident(event.currentTarget.dataset.id)); }
    confirmLink(event) { return this.review(event.currentTarget.dataset.id, true); }
    rejectLink(event) { return this.review(event.currentTarget.dataset.id, false); }
    review(caseId, confirm) {
        return this.perform(async () => {
            await decide({ incidentId: this.selected.incidentId, caseId, confirm });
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
    ingestCurrentCase() {
        return this.perform(async () => {
            const result = JSON.parse(await ingestCases({ caseIds: [this.recordId] }));
            this.notice = `Submitted: ${result.ingested} new, ${result.duplicates} duplicate, ${result.conflicts} conflicting.`;
            await this.loadDashboard();
        });
    }
}
