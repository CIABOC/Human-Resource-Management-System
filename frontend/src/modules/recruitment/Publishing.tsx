import { useMemo, useState } from 'react';
import { Link } from 'react-router-dom';
import { ExternalLink, History, RotateCcw, Send } from 'lucide-react';
import { api, errorMessage } from '@/api/client';
import { useApi } from '@/hooks/useApi';
import { useToast } from '@/components/Toast';
import { Alert, Badge, Card, Checkbox, Empty, Loading, Modal, SelectField, StatusBadge, TextArea, TextField } from '@/components/ui';
import { fmtDate, fmtDateTime } from '@/components/DataTable';
import type { Channel, Publication, PublishPreview, Sor, Vacancy } from './types';

const iso = (d: Date) => d.toISOString().slice(0, 10);
const plusDays = (n: number) => iso(new Date(Date.now() + n * 86400000));

function ModeBadge({ mode }: { mode: Channel['mode'] }) {
  return mode === 'LIVE' ? <Badge tone="success">Live</Badge> : mode === 'SIMULATED' ? <Badge tone="info">Simulated</Badge> : <Badge tone="danger">Not configured</Badge>;
}

/**
 * Publish an approved SOR / vacancy (REQ 8.4, 8.5): choose channels → system-built preview → explicit confirmation.
 * Either the SOR or the vacancy is given; the other is chosen here.
 */
export function PublishDialog({ sor, vacancy, onClose, onPublished }: {
  sor?: Sor; vacancy?: Vacancy; onClose: () => void; onPublished: (p: Publication) => void;
}) {
  const toast = useToast();
  const designationId = sor?.designationId ?? vacancy?.designationId;
  const channels = useApi<Channel[]>('/recruitment/publishing/channels');
  const vacancies = useApi<Vacancy[]>(vacancy ? null : '/recruitment/vacancies', { status: 'OPEN,CLOSED' });
  const sors = useApi<Sor[]>(sor ? null : '/recruitment/sor', { status: 'APPROVED', designationId });
  const [vacancyId, setVacancyId] = useState<string>(vacancy ? String(vacancy.id) : '');
  const [sorId, setSorId] = useState<string>(sor ? String(sor.id) : vacancy?.sorStatus === 'APPROVED' && vacancy.sorId ? String(vacancy.sorId) : '');
  const [opening, setOpening] = useState(vacancy?.openingDate && vacancy.openingDate >= iso(new Date()) ? vacancy.openingDate : iso(new Date()));
  const [closing, setClosing] = useState(vacancy?.closingDate && vacancy.closingDate > iso(new Date()) ? vacancy.closingDate : plusDays(21));
  const [chosen, setChosen] = useState<string[] | null>(null);
  const [preview, setPreview] = useState<PublishPreview | null>(null);
  const [confirmed, setConfirmed] = useState(false);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);

  const selected = chosen ?? (channels.data ?? []).map((c) => c.code);
  const vacancyOptions = useMemo(() => (vacancies.data ?? []).filter((v) => v.designationId === designationId)
    .map((v) => ({ value: String(v.id), label: `${v.referenceNo} — ${v.title} · ${v.orgUnitName ?? v.orgUnitCode} (${v.status.toLowerCase()})` })), [vacancies.data, designationId]);

  const request = () => ({ vacancyId: Number(vacancyId), sorId: sorId ? Number(sorId) : null, openingDate: opening, closingDate: closing, channels: selected });

  const doPreview = async () => {
    setErr(null);
    setBusy(true);
    try {
      const res = await api.post<PublishPreview>('/recruitment/publishing/preview', request());
      setPreview(res.data);
      setConfirmed(false);
    } catch (e) {
      setErr(errorMessage(e));
    } finally {
      setBusy(false);
    }
  };

  const doPublish = async () => {
    if (!preview) return;
    setErr(null);
    setBusy(true);
    try {
      const res = await api.post<Publication>('/recruitment/publishing', { ...request(), previewHash: preview.previewHash });
      const p = res.data;
      const failed = p.posts.filter((x) => x.status === 'FAILED').length;
      toast(failed ? `Published with ${failed} failed channel(s) — retry from the publication` : 'Published to all selected channels', failed ? 'error' : 'success');
      onPublished(p);
    } catch (e) {
      setErr(errorMessage(e));
      setPreview(null);
    } finally {
      setBusy(false);
    }
  };

  return (
    <Modal title={preview ? 'Preview and confirm' : 'Publish vacancy'} onClose={onClose} wide footer={
      preview ? (
        <>
          <button className="btn btn-outline" onClick={() => setPreview(null)} disabled={busy}>Back</button>
          <button className="btn btn-gold" onClick={() => void doPublish()} disabled={!confirmed || busy}><Send /> Publish now</button>
        </>
      ) : (
        <>
          <button className="btn btn-outline" onClick={onClose}>Cancel</button>
          <button className="btn btn-primary" onClick={() => void doPreview()} disabled={busy || !vacancyId || selected.length === 0}>Preview posts</button>
        </>
      )
    }>
      <div className="stack">
        {err && <Alert kind="danger">{err}</Alert>}
        {!preview && (
          <>
            <div className="form-grid cols-2">
              {vacancy ? <TextField label="Vacancy" value={`${vacancy.referenceNo} — ${vacancy.title}`} onChange={() => undefined} disabled />
                : <SelectField label="Vacancy to advertise" value={vacancyId} onChange={setVacancyId} required options={vacancyOptions}
                  help={vacancyOptions.length === 0 && !vacancies.loading ? 'No open vacancy of this designation' : 'Open vacancies (or closed ones to re-advertise) of the same designation'} />}
              {sor ? <TextField label="Scheme of Recruitment" value={`${sor.sorNo} v${sor.versionNo} — ${sor.title}`} onChange={() => undefined} disabled />
                : <SelectField label="Approved SOR" value={sorId} onChange={setSorId} required
                  options={(sors.data ?? []).map((s) => ({ value: String(s.id), label: `${s.sorNo} v${s.versionNo} — ${s.title}` }))}
                  help={(sors.data ?? []).length === 0 && !sors.loading ? 'No approved SOR for this designation yet' : undefined} />}
              <TextField label="Applications open" type="date" value={opening} onChange={setOpening} required />
              <TextField label="Closing date" type="date" value={closing} onChange={setClosing} required />
            </div>
            <div>
              <h4 style={{ margin: '4px 0 8px' }}>Channels</h4>
              {channels.loading && <Loading />}
              <div className="stack" style={{ gap: 6 }}>
                {(channels.data ?? []).map((c) => (
                  <div key={c.code} className="row" style={{ gap: 10, alignItems: 'center' }}>
                    <Checkbox label={c.name} checked={selected.includes(c.code)}
                      onChange={(on) => setChosen(on ? [...selected, c.code] : selected.filter((x) => x !== c.code))} />
                    <ModeBadge mode={c.mode} />
                    <span className="faint" style={{ fontSize: 12 }}>{c.note}{c.maxLength ? ` · max ${c.maxLength} characters` : ''}</span>
                  </div>
                ))}
              </div>
            </div>
            <div className="faint">The text of every post is built automatically from the approved SOR and the vacancy — nothing is retyped.</div>
          </>
        )}
        {preview && (
          <>
            <Alert kind="info">
              <strong>{preview.vacancyRef}</strong> — {preview.vacancyTitle} · SOR {preview.sorRef} · applications {fmtDate(preview.openingDate)} to {fmtDate(preview.closingDate)}
            </Alert>
            {preview.warnings.length > 0 && <Alert kind="warning"><ul style={{ margin: 0, paddingLeft: 18 }}>{preview.warnings.map((w) => <li key={w}>{w}</li>)}</ul></Alert>}
            {preview.posts.map((p) => (
              <Card key={p.channel} title={p.channelName} actions={<div className="row" style={{ gap: 6 }}><ModeBadge mode={p.mode} />
                <span className="faint" style={{ fontSize: 12 }}>{p.length}{p.maxLength ? ` / ${p.maxLength}` : ''} characters{p.shortened ? ' (shortened)' : ''}</span></div>}>
                <div style={{ fontWeight: 600, marginBottom: 6 }}>{p.title}</div>
                <div style={{ whiteSpace: 'pre-wrap', fontSize: 13.5, lineHeight: 1.5 }}>{p.content}</div>
              </Card>
            ))}
            <Checkbox label="I have checked the posts above and confirm they may be published to the selected channels" checked={confirmed} onChange={setConfirmed} />
          </>
        )}
      </div>
    </Modal>
  );
}

/** Publications with per-channel results, retry, update and withdrawal (REQ 8.6, 8.7). */
export function PublicationsPanel({ vacancyId, sorId, canPublish, onChanged }: {
  vacancyId?: number; sorId?: number; canPublish: boolean; onChanged?: () => void;
}) {
  const { data, loading, error, reload } = useApi<Publication[]>('/recruitment/publishing', { vacancyId, sorId });
  if (error) return <Alert kind="danger">{error}</Alert>;
  if (loading && !data) return <Loading />;
  if (!data?.length) return <Card><Empty text="Nothing has been published yet." /></Card>;
  return (
    <div className="stack">
      {data.map((p) => <PublicationCard key={p.id} pub={p} canPublish={canPublish} onChanged={() => { void reload(); onChanged?.(); }} />)}
    </div>
  );
}

function PublicationCard({ pub, canPublish, onChanged }: { pub: Publication; canPublish: boolean; onChanged: () => void }) {
  const toast = useToast();
  const [p, setP] = useState(pub);
  const [history, setHistory] = useState<Publication['events'] | null>(null);
  const [dialog, setDialog] = useState<'update' | 'withdraw' | null>(null);
  const [busy, setBusy] = useState(false);
  const withdrawn = p.status === 'WITHDRAWN';
  const retryable = !withdrawn && p.posts.some((x) => x.status === 'FAILED' || x.status === 'PENDING');

  const done = (np: Publication, msg: string) => {
    setP(np);
    if (history) setHistory(np.events);
    toast(msg, 'success');
    onChanged();
  };

  const retry = async () => {
    setBusy(true);
    try {
      const res = await api.post<Publication>(`/recruitment/publishing/${p.id}/retry`);
      const failed = res.data.posts.filter((x) => x.status === 'FAILED').length;
      done(res.data, failed ? `${failed} channel(s) still failing` : 'All channels posted');
    } catch (e) {
      toast(errorMessage(e), 'error');
    } finally {
      setBusy(false);
    }
  };

  const toggleHistory = async () => {
    if (history) return setHistory(null);
    try {
      setHistory((await api.get<Publication>(`/recruitment/publishing/${p.id}`)).data.events);
    } catch (e) {
      toast(errorMessage(e), 'error');
    }
  };

  return (
    <Card title={`Publication #${p.id} · ${p.vacancyRef}`} actions={<StatusBadge status={p.status} />}>
      <div className="faint" style={{ marginBottom: 10 }}>
        <Link to={`/recruitment/vacancies/${p.vacancyId}?tab=publishing`}>{p.vacancyTitle}</Link> · SOR <Link to={`/recruitment/sor/${p.sorId}`}>{p.sorRef}</Link>
        {' · '}applications {fmtDate(p.openingDate)} – {fmtDate(p.closingDate)} · confirmed {fmtDateTime(p.confirmedAt)} by {p.confirmedBy}
        {p.updatedReason && <> · last update: {p.updatedReason}</>}
        {withdrawn && <> · withdrawn {fmtDateTime(p.withdrawnAt)} by {p.withdrawnBy}: {p.withdrawReason}</>}
      </div>
      <div className="table-wrap">
        <table className="table">
          <thead><tr><th>Channel</th><th>Status</th><th>Post</th><th>Posted</th><th>Attempts</th><th>Last error</th></tr></thead>
          <tbody>
            {p.posts.map((x) => (
              <tr key={x.id}>
                <td>{x.channelName}</td>
                <td><StatusBadge status={x.status} label={x.status === 'WITHDRAW_MANUAL' ? 'Remove by hand' : undefined} /></td>
                <td>{x.postUrl ? <a href={x.postUrl} target="_blank" rel="noreferrer noopener">Open <ExternalLink size={12} /></a> : <span className="faint">—</span>}</td>
                <td>{fmtDateTime(x.postedAt)}{x.updatedAtChannel && <div className="faint" style={{ fontSize: 12 }}>updated {fmtDateTime(x.updatedAtChannel)}</div>}</td>
                <td>{x.attempts}</td>
                <td style={{ maxWidth: 320 }}>{x.lastError ? <span style={{ color: 'var(--danger)' }}>{x.lastError}</span> : <span className="faint">—</span>}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      <div className="row" style={{ gap: 8, marginTop: 12, flexWrap: 'wrap' }}>
        {canPublish && retryable && <button className="btn btn-gold btn-sm" onClick={() => void retry()} disabled={busy}><RotateCcw size={14} /> Retry failed channels</button>}
        {canPublish && !withdrawn && <button className="btn btn-outline btn-sm" onClick={() => setDialog('update')}>Update</button>}
        {canPublish && !withdrawn && <button className="btn btn-outline btn-sm" onClick={() => setDialog('withdraw')}>Withdraw</button>}
        <button className="btn btn-ghost btn-sm" onClick={() => void toggleHistory()}><History size={14} /> {history ? 'Hide history' : 'History'}</button>
      </div>
      {history && (
        <div className="table-wrap" style={{ marginTop: 10 }}>
          <table className="table">
            <thead><tr><th>When</th><th>Channel</th><th>Action</th><th>Outcome</th><th>Detail</th><th>By</th></tr></thead>
            <tbody>
              {history.map((e) => (
                <tr key={e.id}>
                  <td>{fmtDateTime(e.occurredAt)}</td><td>{e.channel ?? '—'}</td><td>{e.action.toLowerCase()}</td>
                  <td><StatusBadge status={e.outcome} /></td>
                  <td>{e.detail}{e.postUrl && <> · <a href={e.postUrl} target="_blank" rel="noreferrer noopener">link</a></>}</td><td>{e.actor}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      {dialog === 'update' && <UpdateDialog pub={p} onClose={() => setDialog(null)} onDone={(np) => { setDialog(null); done(np, 'Publication updated'); }} />}
      {dialog === 'withdraw' && <WithdrawDialog pub={p} onClose={() => setDialog(null)} onDone={(np) => {
        setDialog(null);
        done(np, np.status === 'WITHDRAWN' ? 'Publication withdrawn' : 'Some channels could not be withdrawn — see the history');
      }} />}
    </Card>
  );
}

function UpdateDialog({ pub, onClose, onDone }: { pub: Publication; onClose: () => void; onDone: (p: Publication) => void }) {
  const current = useApi<Sor>(`/recruitment/sor/${pub.sorId}`);
  const sors = useApi<Sor[]>(current.data ? '/recruitment/sor' : null, { status: 'APPROVED', designationId: current.data?.designationId });
  const [closing, setClosing] = useState(pub.closingDate);
  const [sorId, setSorId] = useState('');
  const [reason, setReason] = useState('');
  const [err, setErr] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const newer = (sors.data ?? []).filter((s) => s.id !== pub.sorId);
  const noEdit = pub.posts.filter((x) => !x.canUpdate && (x.status === 'POSTED' || x.status === 'SIMULATED')).map((x) => x.channelName);

  const save = async () => {
    setErr(null);
    setBusy(true);
    try {
      const res = await api.post<Publication>(`/recruitment/publishing/${pub.id}/update`, {
        closingDate: closing !== pub.closingDate ? closing : null, sorId: sorId ? Number(sorId) : null, reason,
      });
      onDone(res.data);
    } catch (e) {
      setErr(errorMessage(e));
    } finally {
      setBusy(false);
    }
  };

  return (
    <Modal title={`Update publication #${pub.id}`} onClose={onClose} footer={
      <><button className="btn btn-outline" onClick={onClose}>Cancel</button><button className="btn btn-primary" onClick={() => void save()} disabled={busy}>Update posts</button></>
    }>
      <div className="stack">
        {err && <Alert kind="danger">{err}</Alert>}
        <TextField label="Closing date" type="date" value={closing} onChange={setClosing} required />
        <SelectField label="Newer approved SOR version" value={sorId} onChange={setSorId} placeholder={`Keep ${pub.sorRef}`}
          options={newer.map((s) => ({ value: String(s.id), label: `${s.sorNo} v${s.versionNo} — ${s.title}` }))} />
        <TextArea label="Reason for the update" value={reason} onChange={setReason} required rows={2} />
        <div className="faint">The posts are rebuilt from the SOR and pushed to every channel that allows editing.</div>
        {noEdit.length > 0 && <Alert kind="warning">{noEdit.join(', ')} do not allow the system to edit posts; a manual follow-up will be recorded for them.</Alert>}
      </div>
    </Modal>
  );
}

function WithdrawDialog({ pub, onClose, onDone }: { pub: Publication; onClose: () => void; onDone: (p: Publication) => void }) {
  const [reason, setReason] = useState('');
  const [err, setErr] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const manual = pub.posts.filter((x) => !x.canWithdraw && (x.status === 'POSTED' || x.status === 'SIMULATED')).map((x) => x.channelName);

  const save = async () => {
    setErr(null);
    setBusy(true);
    try {
      onDone((await api.post<Publication>(`/recruitment/publishing/${pub.id}/withdraw`, { reason })).data);
    } catch (e) {
      setErr(errorMessage(e));
    } finally {
      setBusy(false);
    }
  };

  return (
    <Modal title={`Withdraw publication #${pub.id}`} onClose={onClose} footer={
      <><button className="btn btn-outline" onClick={onClose}>Cancel</button><button className="btn btn-danger" onClick={() => void save()} disabled={busy}>Withdraw</button></>
    }>
      <div className="stack">
        {err && <Alert kind="danger">{err}</Alert>}
        <TextArea label="Reason" value={reason} onChange={setReason} required rows={2} />
        <div className="faint">Posts are removed from every channel that allows it. The vacancy returns to Open (or Closed if applications were received).</div>
        {manual.length > 0 && <Alert kind="warning">{manual.join(', ')} must be removed by hand; this will be recorded.</Alert>}
      </div>
    </Modal>
  );
}
