import { useEffect, useMemo, useState } from 'react';
import { Link, useNavigate, useParams, useSearchParams } from 'react-router-dom';
import { CheckCircle2, Circle, Download, FilePlus2, Printer, Send } from 'lucide-react';
import type { AxiosError } from 'axios';
import { api, download, errorMessage } from '@/api/client';
import { useApi } from '@/hooks/useApi';
import { useAuth } from '@/auth/AuthContext';
import { useToast } from '@/components/Toast';
import { Alert, Card, ConfirmDialog, DL, Loading, PageHeader, SelectField, StatusBadge, Tabs, TextArea, TextField } from '@/components/ui';
import { DataTable, fmtDate, fmtDateTime } from '@/components/DataTable';
import { DesignationSelect } from '@/components/pickers';
import { PublicationsPanel, PublishDialog } from './Publishing';
import { TRANSLATABLE, type Lang, type SelectionMethod, type Sor, type SorRendered, type TranslatableField, type Translations } from './types';

type TabKey = 'form' | 'preview' | 'versions' | 'publications';

type Draft = {
  designationId?: number | null; sorNo?: string; title?: string; grade?: string | null; salaryCode?: string | null;
  serviceReference?: string | null; educationalQualifications?: string | null; experience?: string | null;
  ageMin?: number | null; ageMax?: number | null; ageReference?: string | null; competencies?: string | null;
  selectionMethod?: string | null; selectionDetails?: string | null; otherConditions?: string | null; translations: Translations;
};

const FIELD_LABEL: Record<TranslatableField, string> = {
  title: 'Title', serviceReference: 'Service / circular reference', educationalQualifications: 'Educational qualifications',
  experience: 'Experience', ageReference: 'Age reckoned as at', competencies: 'Competencies', selectionDetails: 'Selection details',
  otherConditions: 'Other conditions',
};
const LANGS: { key: Lang; label: string }[] = [{ key: 'en', label: 'English' }, { key: 'si', label: 'සිංහල' }, { key: 'ta', label: 'தமிழ்' }];

const fromSor = (s: Sor): Draft => ({
  designationId: s.designationId, title: s.title, grade: s.grade, salaryCode: s.salaryCode, serviceReference: s.serviceReference,
  educationalQualifications: s.educationalQualifications, experience: s.experience, ageMin: s.ageMin, ageMax: s.ageMax,
  ageReference: s.ageReference, competencies: s.competencies, selectionMethod: s.selectionMethod, selectionDetails: s.selectionDetails,
  otherConditions: s.otherConditions, translations: s.translations ?? {},
});

/** Mirrors SorService.missingFields so the checklist matches what the server will require on submission. */
function checklist(d: Draft): [string, boolean][] {
  const has = (v?: string | null) => !!v && v.trim() !== '';
  return [
    ['Designation and title', !!d.designationId],
    ['Grade and salary scale', has(d.grade) && has(d.salaryCode)],
    ['Educational qualifications', has(d.educationalQualifications)],
    ['Experience', has(d.experience)],
    ['Age limits and reckoning date', d.ageMin != null && d.ageMax != null && has(d.ageReference)],
    ['Method of selection', has(d.selectionMethod)],
  ];
}

/** Guided SOR form, official-format preview, versions and publications (spec v2.1 REQ 8.1-8.7). */
export default function SorDetailPage() {
  const { id } = useParams();
  const isNew = id === 'new';
  const nav = useNavigate();
  const toast = useToast();
  const { can } = useAuth();
  const manage = can('SOR_MANAGE');
  const publisher = can('SOR_PUBLISH');
  const [params, setParams] = useSearchParams();
  const tab = (isNew ? 'form' : (params.get('tab') as TabKey) || 'form');
  const { data: sor, error, setData } = useApi<Sor>(isNew ? null : `/recruitment/sor/${id}`);
  const methods = useApi<SelectionMethod[]>('/recruitment/sor/selection-methods');
  const [draft, setDraft] = useState<Draft>({ translations: {} });
  const [err, setErr] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [dialog, setDialog] = useState<'submit' | 'version' | 'discard' | 'publish' | null>(null);
  const [reason, setReason] = useState('');
  const [pubKey, setPubKey] = useState(0);

  useEffect(() => {
    if (sor) setDraft(fromSor(sor));
  }, [sor]);

  const editable = isNew || (!!sor && manage && (sor.status === 'DRAFT' || sor.status === 'RETURNED'));
  const set = (patch: Partial<Draft>) => setDraft((d) => ({ ...d, ...patch }));
  const setTr = (lang: 'si' | 'ta', field: TranslatableField, v: string) =>
    setDraft((d) => ({ ...d, translations: { ...d.translations, [lang]: { ...(d.translations[lang] ?? {}), [field]: v } } }));

  if (error) return <Alert kind="danger">{error}</Alert>;
  if (!isNew && !sor) return <Loading />;

  const save = async (): Promise<Sor | null> => {
    setErr(null);
    setBusy(true);
    try {
      const body = { ...draft, ageMin: draft.ageMin ?? null, ageMax: draft.ageMax ?? null };
      const res = isNew ? await api.post<Sor>('/recruitment/sor', body) : await api.put<Sor>(`/recruitment/sor/${id}`, body);
      toast('SOR saved', 'success');
      if (isNew) nav(`/recruitment/sor/${res.data.id}`, { replace: true });
      else setData(res.data);
      return res.data;
    } catch (e) {
      setErr(errorMessage(e));
      return null;
    } finally {
      setBusy(false);
    }
  };

  const act = async (fn: () => Promise<{ data: Sor }>, msg: string, go?: boolean) => {
    setErr(null);
    setBusy(true);
    try {
      const res = await fn();
      setDialog(null);
      setReason('');
      toast(msg, 'success');
      if (go) nav(`/recruitment/sor/${res.data.id}`);
      else setData(res.data);
    } catch (e) {
      setDialog(null);
      setErr(errorMessage(e));
    } finally {
      setBusy(false);
    }
  };

  const submit = async () => {
    const saved = await save();
    if (saved) await act(() => api.post<Sor>(`/recruitment/sor/${saved.id}/submit`), 'Submitted for approval');
  };

  const discard = async () => {
    try {
      await api.delete(`/recruitment/sor/${id}`);
      toast('Draft discarded', 'success');
      nav('/recruitment/sor');
    } catch (e) {
      setDialog(null);
      setErr(errorMessage(e));
    }
  };

  const actions = !isNew && sor && (
    <div className="row" style={{ gap: 8, flexWrap: 'wrap' }}>
      {editable && <button className="btn btn-outline" onClick={() => void save()} disabled={busy}>Save draft</button>}
      {editable && <button className="btn btn-gold" onClick={() => setDialog('submit')} disabled={busy}><Send /> Submit for approval</button>}
      {manage && sor.status === 'APPROVED' && sor.latest && <button className="btn btn-outline" onClick={() => setDialog('version')}><FilePlus2 /> New version</button>}
      {publisher && sor.status === 'APPROVED' && <button className="btn btn-gold" onClick={() => setDialog('publish')}><Send /> Publish</button>}
      {manage && sor.status === 'DRAFT' && !sor.workflowInstanceId && <button className="btn btn-ghost" onClick={() => setDialog('discard')}>Discard</button>}
    </div>
  );

  return (
    <>
      <PageHeader eyebrow={isNew ? 'Scheme of Recruitment' : `Scheme of Recruitment ${sor!.sorNo} · version ${sor!.versionNo}`}
        title={isNew ? 'New Scheme of Recruitment' : sor!.title}
        subtitle={!isNew && <><StatusBadge status={sor!.status} /> {sor!.designationName}{sor!.locked && ' · locked'}{!sor!.latest && ' · a later version exists'}</>}
        actions={isNew ? <button className="btn btn-gold" onClick={() => void save()} disabled={busy}>Create draft</button> : actions} />
      {!isNew && (
        <Tabs<TabKey> value={tab} onChange={(k) => setParams({ tab: k })} tabs={[
          { key: 'form', label: editable ? 'Guided form' : 'Details' }, { key: 'preview', label: 'Official format' },
          { key: 'versions', label: 'Versions' }, { key: 'publications', label: 'Publications' },
        ]} />
      )}
      {err && <Alert kind="danger">{err}</Alert>}
      {sor?.status === 'RETURNED' && <Alert kind="warning">Returned for correction — see the comments in the approval request, update the SOR and submit it again.</Alert>}
      {sor?.status === 'PENDING' && <Alert kind="info">Awaiting approval{sor.workflowInstanceId && <> (request <Link to="/approvals">#{sor.workflowInstanceId}</Link>)</>}. The SOR cannot be changed meanwhile.</Alert>}
      {sor?.changeReason && <Alert kind="info">Reason for version {sor.versionNo}: {sor.changeReason}</Alert>}

      {tab === 'form' && (editable ? <GuidedForm draft={draft} set={set} setTr={setTr} methods={methods.data ?? []} isNew={isNew} />
        : <Summary sor={sor!} />)}
      {tab === 'preview' && sor && <PreviewTab sor={sor} />}
      {tab === 'versions' && sor && <VersionsTab sor={sor} />}
      {tab === 'publications' && sor && <PublicationsPanel key={pubKey} sorId={sor.id} canPublish={publisher} />}

      {dialog === 'submit' && (
        <ConfirmDialog title="Submit for approval" confirmLabel="Save and submit" busy={busy} onCancel={() => setDialog(null)} onConfirm={() => void submit()}
          message="The SOR is saved and sent to the approver. Once approved it is locked; later changes need a new version with a reason." />
      )}
      {dialog === 'version' && (
        <ConfirmDialog title={`New version of ${sor!.sorNo}`} confirmLabel="Create version" busy={busy || !reason.trim()} onCancel={() => setDialog(null)}
          onConfirm={() => void act(() => api.post<Sor>(`/recruitment/sor/${id}/versions`, { reason }), 'New draft version created', true)}
          message="The approved version stays in force until the new version is approved.">
          <TextArea label="Reason for the change" value={reason} onChange={setReason} required rows={3} />
        </ConfirmDialog>
      )}
      {dialog === 'discard' && (
        <ConfirmDialog title="Discard draft" danger confirmLabel="Discard" onCancel={() => setDialog(null)} onConfirm={() => void discard()}
          message="This draft was never submitted and will be deleted." />
      )}
      {dialog === 'publish' && sor && (
        <PublishDialog sor={sor} onClose={() => setDialog(null)} onPublished={() => {
          setDialog(null);
          setPubKey((k) => k + 1);
          setParams({ tab: 'publications' });
        }} />
      )}
    </>
  );
}

function GuidedForm({ draft, set, setTr, methods, isNew }: {
  draft: Draft; set: (p: Partial<Draft>) => void; setTr: (l: 'si' | 'ta', f: TranslatableField, v: string) => void; methods: SelectionMethod[]; isNew: boolean;
}) {
  const [trLang, setTrLang] = useState<'si' | 'ta'>('si');
  const checks = checklist(draft);
  const num = (v: string) => (v === '' ? null : Number(v));
  const english: Record<TranslatableField, string | null | undefined> = {
    title: draft.title, serviceReference: draft.serviceReference, educationalQualifications: draft.educationalQualifications,
    experience: draft.experience, ageReference: draft.ageReference, competencies: draft.competencies,
    selectionDetails: draft.selectionDetails, otherConditions: draft.otherConditions,
  };
  return (
    <div className="grid" style={{ gridTemplateColumns: 'minmax(0, 1fr) 260px', gap: 18, alignItems: 'start' }}>
      <div className="stack">
        <Card title="1 · Post">
          <div className="form-grid">
            <DesignationSelect value={draft.designationId} onChange={(v) => set({ designationId: v ? Number(v) : null })} required />
            {isNew ? <TextField label="SOR number" value={draft.sorNo} onChange={(v) => set({ sorNo: v })} help="Leave blank to number automatically" />
              : <span />}
            <TextField label="Title of the post" value={draft.title} onChange={(v) => set({ title: v })} className="span-all"
              help="Leave blank to use the designation name" />
            <TextField label="Grade" value={draft.grade} onChange={(v) => set({ grade: v })} help="Taken from the designation when left blank" />
            <TextField label="Salary scale / code" value={draft.salaryCode} onChange={(v) => set({ salaryCode: v })} help="Taken from the designation when left blank" />
            <TextField label="Applicable service / circular reference" value={draft.serviceReference} onChange={(v) => set({ serviceReference: v })} className="span-all" />
          </div>
        </Card>
        <Card title="2 · Qualifications and experience">
          <div className="stack">
            <TextArea label="Educational qualifications" value={draft.educationalQualifications} onChange={(v) => set({ educationalQualifications: v })} rows={5} required
              help="One requirement per line" />
            <TextArea label="Experience" value={draft.experience} onChange={(v) => set({ experience: v })} rows={4} required help="Write “Not required” if none" />
          </div>
        </Card>
        <Card title="3 · Age limits">
          <div className="form-grid cols-3">
            <TextField label="Minimum age" type="number" min={16} max={70} value={draft.ageMin} onChange={(v) => set({ ageMin: num(v) })} required />
            <TextField label="Maximum age" type="number" min={16} max={70} value={draft.ageMax} onChange={(v) => set({ ageMax: num(v) })} required />
            <TextField label="Age reckoned as at" value={draft.ageReference} onChange={(v) => set({ ageReference: v })} required help="e.g. the closing date of applications" />
          </div>
        </Card>
        <Card title="4 · Competencies">
          <TextArea label="Competencies" value={draft.competencies} onChange={(v) => set({ competencies: v })} rows={4} />
        </Card>
        <Card title="5 · Method of selection">
          <div className="stack">
            <SelectField label="Selection method" value={draft.selectionMethod} onChange={(v) => set({ selectionMethod: v || null })} required
              options={methods.filter((m) => m.active || m.code === draft.selectionMethod).map((m) => ({ value: m.code, label: m.nameEn }))} />
            <TextArea label="Selection details" value={draft.selectionDetails} onChange={(v) => set({ selectionDetails: v })} rows={3}
              help="Subjects, marks, interview criteria" />
          </div>
        </Card>
        <Card title="6 · Other conditions">
          <TextArea label="Other conditions" value={draft.otherConditions} onChange={(v) => set({ otherConditions: v })} rows={3} />
        </Card>
        <Card title="7 · Sinhala and Tamil text" actions={
          <Tabs value={trLang} onChange={setTrLang} tabs={[{ key: 'si', label: 'සිංහල' }, { key: 'ta', label: 'தமிழ்' }]} />}>
          <div className="faint" style={{ marginBottom: 10 }}>Fields left blank use the English text in the {trLang === 'si' ? 'Sinhala' : 'Tamil'} SOR.</div>
          <div className="stack">
            {TRANSLATABLE.filter((f) => english[f]).map((f) => (
              <TextArea key={`${trLang}-${f}`} label={FIELD_LABEL[f]} value={draft.translations[trLang]?.[f] ?? ''} onChange={(v) => setTr(trLang, f, v)}
                rows={f === 'title' || f === 'ageReference' || f === 'serviceReference' ? 1 : 3} help={`English: ${english[f]!.slice(0, 120)}${english[f]!.length > 120 ? '…' : ''}`} />
            ))}
            {TRANSLATABLE.every((f) => !english[f]) && <div className="faint">Enter the English text first.</div>}
          </div>
        </Card>
      </div>
      <Card title="Ready to submit?">
        <div className="stack" style={{ gap: 8 }}>
          {checks.map(([label, ok]) => (
            <div key={label} className="row" style={{ gap: 8, alignItems: 'center', color: ok ? 'var(--success)' : 'var(--text-muted, #667)' }}>
              {ok ? <CheckCircle2 size={16} /> : <Circle size={16} />} <span>{label}</span>
            </div>
          ))}
        </div>
      </Card>
    </div>
  );
}

function Summary({ sor }: { sor: Sor }) {
  return (
    <div className="grid grid-2">
      <Card title="Post">
        <DL items={[
          ['SOR', `${sor.sorNo} v${sor.versionNo}`], ['Designation', sor.designationName], ['Grade', sor.grade], ['Salary scale', sor.salaryCode],
          ['Service / circular reference', sor.serviceReference], ['Age limits', sor.ageMin != null ? `${sor.ageMin} – ${sor.ageMax} years as at ${sor.ageReference ?? '—'}` : null],
          ['Method of selection', sor.selectionMethodName ?? sor.selectionMethod],
          ['Approved', sor.approvedAt ? `${fmtDateTime(sor.approvedAt)} by ${sor.approvedBy}` : null],
        ]} />
      </Card>
      <Card title="Requirements">
        {([['Educational qualifications', sor.educationalQualifications], ['Experience', sor.experience], ['Competencies', sor.competencies],
          ['Selection details', sor.selectionDetails], ['Other conditions', sor.otherConditions]] as [string, string | null | undefined][])
          .filter(([, v]) => v).map(([k, v]) => <div key={k}><h4 style={{ margin: '6px 0 4px' }}>{k}</h4><p style={{ whiteSpace: 'pre-wrap', margin: 0 }}>{v}</p></div>)}
      </Card>
    </div>
  );
}

function PreviewTab({ sor }: { sor: Sor }) {
  const toast = useToast();
  const [lang, setLang] = useState<Lang>('en');
  const { data, loading, error } = useApi<SorRendered>(`/recruitment/sor/${sor.id}/render`, { lang });

  const pdf = async () => {
    try {
      await download(`/recruitment/sor/${sor.id}/pdf?lang=${lang}`);
    } catch (e) {
      const blob = (e as AxiosError<Blob>).response?.data;
      let msg = errorMessage(e);
      if (blob instanceof Blob) {
        try {
          msg = JSON.parse(await blob.text()).message ?? msg;
        } catch { /* not JSON */ }
      }
      toast(msg, 'error');
    }
  };

  return (
    <Card title="Official format" actions={
      <div className="row" style={{ gap: 8, alignItems: 'center' }}>
        <Tabs value={lang} onChange={setLang} tabs={LANGS} />
        {data && <button className="btn btn-outline btn-sm" onClick={() => printSor(data)}><Printer size={14} /> Print</button>}
        <button className="btn btn-outline btn-sm" onClick={() => void pdf()}><Download size={14} /> PDF</button>
      </div>}>
      {error && <Alert kind="danger">{error}</Alert>}
      {loading && !data && <Loading />}
      {data && (
        <>
          {!data.approved && <Alert kind="warning">Draft — not approved. The document is marked as a draft until the SOR is approved.</Alert>}
          {data.untranslated.length > 0 && <Alert kind="info">Not yet translated (shown in English): {data.untranslated.map((f) => FIELD_LABEL[f as TranslatableField] ?? f).join(', ')}</Alert>}
          <SorDocument doc={data} />
        </>
      )}
    </Card>
  );
}

function SorDocument({ doc }: { doc: SorRendered }) {
  return (
    <div style={{ maxWidth: 780, margin: '0 auto', padding: '24px 32px', background: 'var(--surface)', border: '1px solid var(--border)', borderRadius: 8, lineHeight: 1.6 }}>
      {doc.blocks.map((b, i) => b.kind === 'heading'
        ? <div key={i} style={{ fontWeight: 700, color: 'var(--navy-800)', marginTop: i < 2 ? 0 : 14, textAlign: i < 2 ? 'center' : 'left', fontSize: i < 2 ? 16 : 14.5 }}>{b.text}</div>
        : <div key={i} style={{ whiteSpace: 'pre-wrap', minHeight: b.text ? undefined : 8 }}>{b.text}</div>)}
    </div>
  );
}

/** Browser print of the rendered SOR — works for Sinhala and Tamil without a server font. Text is set with textContent (no HTML injection). */
function printSor(doc: SorRendered) {
  const w = window.open('', '_blank', 'width=820,height=960');
  if (!w) return;
  w.document.title = `${doc.sorNo} v${doc.versionNo} (${doc.language})`;
  const style = w.document.createElement('style');
  style.textContent = `body{font-family:'Noto Sans Sinhala','Noto Sans Tamil','Iskoola Pota','Latha',serif;margin:48px;color:#111;line-height:1.6}
    h3{color:#14213D;margin:14px 0 4px;font-size:15px}h3.c{text-align:center}.p{white-space:pre-wrap}.draft{color:#b00;text-align:right;font-weight:bold}`;
  w.document.head.appendChild(style);
  if (!doc.approved) {
    const d = w.document.createElement('div');
    d.className = 'draft';
    d.textContent = `DRAFT — NOT APPROVED (${doc.status})`;
    w.document.body.appendChild(d);
  }
  doc.blocks.forEach((b, i) => {
    const el = w.document.createElement(b.kind === 'heading' ? 'h3' : 'div');
    if (b.kind === 'heading' && i < 2) el.className = 'c';
    else if (b.kind !== 'heading') el.className = 'p';
    el.textContent = b.text || ' ';
    w.document.body.appendChild(el);
  });
  w.focus();
  w.print();
}

function VersionsTab({ sor }: { sor: Sor }) {
  const nav = useNavigate();
  const { data, loading } = useApi<Sor[]>(`/recruitment/sor/${sor.id}/versions`);
  const rows = useMemo(() => data ?? [], [data]);
  return (
    <Card pad={false}>
      <DataTable<Sor> rows={rows} loading={loading} onRowClick={(s) => nav(`/recruitment/sor/${s.id}`)}
        columns={[
          { key: 'versionNo', header: 'Version', render: (s) => <>v{s.versionNo}{s.id === sor.id && <span className="faint"> (this)</span>}</> },
          { key: 'status', header: 'Status', render: (s) => <StatusBadge status={s.status} /> },
          { key: 'changeReason', header: 'Reason for change', render: (s) => s.changeReason ?? (s.versionNo === 1 ? 'Original' : '—') },
          { key: 'createdAt', header: 'Created', render: (s) => `${fmtDate(s.createdAt)} · ${s.createdBy ?? ''}` },
          { key: 'approvedAt', header: 'Approved', render: (s) => (s.approvedAt ? `${fmtDate(s.approvedAt)} · ${s.approvedBy ?? ''}` : '—') },
        ]} />
    </Card>
  );
}
