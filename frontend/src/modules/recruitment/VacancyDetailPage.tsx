import { useState } from 'react';
import { Link, useParams, useSearchParams } from 'react-router-dom';
import { Send } from 'lucide-react';
import { useApi } from '@/hooks/useApi';
import { api, errorMessage } from '@/api/client';
import { useAuth } from '@/auth/AuthContext';
import { useToast } from '@/components/Toast';
import { Alert, Card, DL, Loading, PageHeader, StatusBadge, Tabs } from '@/components/ui';
import { fmtDate } from '@/components/DataTable';
import type { Vacancy } from './types';
import { draftFrom, VacancyForm } from './VacancyForm';
import { ApplicantsTab, ExamsTab, InterviewsTab, LettersTab, SelectionTab } from './VacancyTabs';
import { PublicationsPanel, PublishDialog } from './Publishing';

type TabKey = 'overview' | 'applicants' | 'exams' | 'interviews' | 'selection' | 'letters' | 'publishing';

/** Manual status changes allowed by the server (REQ 5.4). ADVERTISED is reached only by publishing (REQ 8.4). */
const NEXT: Record<string, { to: string; label: string }[]> = {
  FORECAST: [{ to: 'OPEN', label: 'Open now' }, { to: 'FROZEN', label: 'Freeze' }, { to: 'CANCELLED', label: 'Cancel' }],
  OPEN: [{ to: 'FROZEN', label: 'Freeze' }, { to: 'CANCELLED', label: 'Cancel' }],
  ADVERTISED: [{ to: 'CLOSED', label: 'Close applications' }],
  CLOSED: [{ to: 'ADVERTISED', label: 'Re-open applications' }, { to: 'OPEN', label: 'Back to open' }, { to: 'CANCELLED', label: 'Cancel' }],
  FROZEN: [{ to: 'OPEN', label: 'Unfreeze' }, { to: 'CANCELLED', label: 'Cancel' }],
};

export default function VacancyDetailPage() {
  const { id } = useParams();
  const [params, setParams] = useSearchParams();
  const tab = (params.get('tab') as TabKey) || 'overview';
  const { can } = useAuth();
  const toast = useToast();
  const manage = can('REC_MANAGE');
  const publisher = can('SOR_PUBLISH');
  const { data: v, error, reload, setData } = useApi<Vacancy>(`/recruitment/vacancies/${id}`);
  const [editing, setEditing] = useState(false);
  const [publishing, setPublishing] = useState(false);
  const [pubKey, setPubKey] = useState(0);

  if (error) return <Alert kind="danger">{error}</Alert>;
  if (!v) return <Loading />;

  const setStatus = async (status: string) => {
    let remarks: string | null = null;
    if (status === 'CANCELLED' || status === 'FROZEN') {
      remarks = window.prompt(`Reason to ${status === 'CANCELLED' ? 'cancel' : 'freeze'} this vacancy`);
      if (!remarks?.trim()) return;
    }
    try {
      const res = await api.post<Vacancy>(`/recruitment/vacancies/${v.id}/status`, { status, remarks });
      setData(res.data);
      toast(`Vacancy is now ${res.data.status.toLowerCase()}`, 'success');
    } catch (e) {
      toast(errorMessage(e), 'error');
    }
  };

  return (
    <>
      <PageHeader eyebrow={`Vacancy ${v.referenceNo}`} title={v.title} subtitle={<><StatusBadge status={v.status} /> {v.designationName} · {v.orgUnitName}</>}
        actions={(manage || publisher) && (
          <div className="row">
            {publisher && (v.status === 'OPEN' || v.status === 'CLOSED') && (
              <button className="btn btn-gold" onClick={() => setPublishing(true)}><Send /> Publish</button>
            )}
            {manage && (NEXT[v.status] ?? []).map((n) => (
              <button key={n.to} className="btn btn-outline" onClick={() => void setStatus(n.to)}>{n.label}</button>
            ))}
            {manage && v.status !== 'FILLED' && v.status !== 'CANCELLED' && <button className="btn btn-outline" onClick={() => setEditing(true)}>Edit</button>}
          </div>
        )} />
      <Tabs<TabKey> value={tab} onChange={(k) => setParams({ tab: k })} tabs={[
        { key: 'overview', label: 'Overview' }, { key: 'applicants', label: `Applicants (${v.applicants})` },
        { key: 'exams', label: 'Examinations' }, { key: 'interviews', label: 'Interviews' },
        { key: 'selection', label: 'Selection' }, { key: 'letters', label: 'Correspondence' },
        { key: 'publishing', label: 'Publishing' },
      ]} />
      {tab === 'overview' && (
        <div className="grid grid-2">
          <Card title="Vacancy">
            <DL items={[
              ['Reference', v.referenceNo], ['Designation', v.designationName], ['Unit', v.orgUnitName], ['Posts', v.numPosts],
              ['Scheme of Recruitment', v.sorId ? <><Link to={`/recruitment/sor/${v.sorId}`}>{v.sorRef}</Link> <StatusBadge status={v.sorStatus} /></> : null],
              ['Opening date', fmtDate(v.openingDate)], ['Closing date', fmtDate(v.closingDate)],
              ['Ranking weights', `Examinations ${v.examWeight}% · Interview ${v.interviewWeight}%`],
              ['Created', `${fmtDate(v.createdAt)} by ${v.createdBy ?? '—'}`],
            ]} />
            {v.description && <><h4>Description</h4><p style={{ whiteSpace: 'pre-wrap' }}>{v.description}</p></>}
            {v.requirements && <><h4>Requirements</h4><p style={{ whiteSpace: 'pre-wrap' }}>{v.requirements}</p></>}
          </Card>
          <Card title="Application pipeline">
            <DL items={Object.entries(v.applicantsByStatus).map(([k, n]) => [k.replace(/_/g, ' ').toLowerCase(), n] as [string, number])} />
            {v.applicants === 0 && <div className="faint">No applications recorded yet.</div>}
          </Card>
        </div>
      )}
      {tab === 'applicants' && <ApplicantsTab vacancy={v} onChanged={reload} />}
      {tab === 'exams' && <ExamsTab vacancy={v} />}
      {tab === 'interviews' && <InterviewsTab vacancy={v} />}
      {tab === 'selection' && <SelectionTab vacancy={v} onChanged={reload} />}
      {tab === 'letters' && <LettersTab vacancy={v} />}
      {tab === 'publishing' && <PublicationsPanel key={pubKey} vacancyId={v.id} canPublish={publisher} onChanged={reload} />}
      {publishing && (
        <PublishDialog vacancy={v} onClose={() => setPublishing(false)} onPublished={() => {
          setPublishing(false);
          setPubKey((k) => k + 1);
          void reload();
          setParams({ tab: 'publishing' });
        }} />
      )}
      {editing && (
        <VacancyForm id={v.id} initial={draftFrom(v)} onClose={() => setEditing(false)} onSaved={(nv) => {
          setEditing(false);
          setData(nv);
          toast('Vacancy saved', 'success');
        }} />
      )}
    </>
  );
}
