import { useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { Plus } from 'lucide-react';
import { api, errorMessage } from '@/api/client';
import { useApi } from '@/hooks/useApi';
import { useAuth } from '@/auth/AuthContext';
import { useToast } from '@/components/Toast';
import { Alert, Card, Checkbox, Modal, PageHeader, SelectField, StatusBadge, Tabs, TextArea, TextField } from '@/components/ui';
import { DataTable, fmtDate } from '@/components/DataTable';
import type { Sor, SorTemplate } from './types';

const LANG_LABEL: Record<string, string> = { en: 'English', si: 'සිංහල', ta: 'தமிழ்' };

/** Schemes of Recruitment register and the official SOR templates (spec v2.1 REQ 8.1-8.3). */
export default function SorListPage() {
  const nav = useNavigate();
  const { can } = useAuth();
  const manage = can('SOR_MANAGE');
  const [tab, setTab] = useState<'schemes' | 'templates'>('schemes');
  const [status, setStatus] = useState('');
  const [latestOnly, setLatestOnly] = useState(true);
  const { data, loading, error } = useApi<Sor[]>('/recruitment/sor', { status, latestOnly });

  return (
    <>
      <PageHeader eyebrow="Recruitment" title="Schemes of Recruitment"
        subtitle="Prepare, approve and version SORs; approved SORs are locked and can be published by the Publisher"
        actions={manage && <button className="btn btn-gold" onClick={() => nav('/recruitment/sor/new')}><Plus /> New SOR</button>} />
      <Tabs value={tab} onChange={setTab} tabs={[{ key: 'schemes', label: 'Schemes' }, { key: 'templates', label: 'Official templates' }]} />
      {tab === 'schemes' && (
        <>
          <Card>
            <div className="row" style={{ gap: 16, alignItems: 'flex-end', flexWrap: 'wrap' }}>
              <SelectField label="Status" value={status} onChange={setStatus} placeholder="All"
                options={['DRAFT', 'PENDING', 'RETURNED', 'APPROVED', 'REJECTED', 'SUPERSEDED'].map((s) => ({ value: s, label: s.toLowerCase() }))} />
              <Checkbox label="Latest version only" checked={latestOnly} onChange={setLatestOnly} />
            </div>
          </Card>
          {error && <Alert kind="danger">{error}</Alert>}
          <Card pad={false}>
            <DataTable<Sor> rows={data} loading={loading} onRowClick={(s) => nav(`/recruitment/sor/${s.id}`)} empty="No Schemes of Recruitment yet"
              columns={[
                { key: 'sorNo', header: 'SOR No.' },
                { key: 'versionNo', header: 'Ver.', render: (s) => `v${s.versionNo}` },
                { key: 'title', header: 'Title' },
                { key: 'designationName', header: 'Designation' },
                { key: 'grade', header: 'Grade' },
                { key: 'status', header: 'Status', render: (s) => <StatusBadge status={s.status} /> },
                { key: 'approvedAt', header: 'Approved', render: (s) => fmtDate(s.approvedAt) },
                { key: 'updatedAt', header: 'Last change', render: (s) => `${fmtDate(s.updatedAt ?? s.createdAt)} · ${s.updatedBy ?? s.createdBy ?? ''}` },
              ]} />
          </Card>
        </>
      )}
      {tab === 'templates' && <TemplatesTab manage={manage} />}
    </>
  );
}

function TemplatesTab({ manage }: { manage: boolean }) {
  const toast = useToast();
  const { data, loading, reload } = useApi<SorTemplate[]>('/recruitment/sor/templates');
  const placeholders = useApi<string[]>('/recruitment/sor/templates/placeholders');
  const [edit, setEdit] = useState<SorTemplate | null>(null);
  const [err, setErr] = useState<string | null>(null);

  const save = async () => {
    if (!edit) return;
    setErr(null);
    try {
      await api.put(`/recruitment/sor/templates/${edit.id}`, { name: edit.name, body: edit.body, active: edit.active });
      setEdit(null);
      toast('Template saved', 'success');
      void reload();
    } catch (e) {
      setErr(errorMessage(e));
    }
  };

  return (
    <>
      <Card pad={false}>
        <DataTable<SorTemplate> rows={data} loading={loading} onRowClick={manage ? (t) => setEdit({ ...t }) : undefined}
          columns={[
            { key: 'language', header: 'Language', render: (t) => LANG_LABEL[t.language] ?? t.language },
            { key: 'name', header: 'Name' },
            { key: 'active', header: 'Status', render: (t) => <StatusBadge status={t.active ? 'ACTIVE' : 'INACTIVE'} /> },
          ]} />
      </Card>
      <div className="faint" style={{ marginTop: 8 }}>Lines starting with “# ” are headings; values in {'{{ }}'} are filled from the SOR. Every change is audited.</div>
      {edit && (
        <Modal title={`Edit template — ${LANG_LABEL[edit.language]}`} onClose={() => setEdit(null)} wide footer={
          <><button className="btn btn-outline" onClick={() => setEdit(null)}>Cancel</button><button className="btn btn-primary" onClick={() => void save()}>Save</button></>
        }>
          <div className="stack">
            {err && <Alert kind="danger">{err}</Alert>}
            <TextField label="Name" value={edit.name} onChange={(v) => setEdit({ ...edit, name: v })} required />
            <TextArea label="Template" value={edit.body} onChange={(v) => setEdit({ ...edit, body: v })} rows={18} />
            {edit.language !== 'en' && <Checkbox label="Active" checked={edit.active} onChange={(v) => setEdit({ ...edit, active: v })} />}
            <div className="faint">Placeholders: {(placeholders.data ?? []).map((p) => `{{${p}}}`).join(' ')}</div>
          </div>
        </Modal>
      )}
    </>
  );
}
