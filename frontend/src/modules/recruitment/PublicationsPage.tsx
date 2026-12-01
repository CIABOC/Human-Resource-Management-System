import { useState } from 'react';
import { Send } from 'lucide-react';
import { useApi } from '@/hooks/useApi';
import { useAuth } from '@/auth/AuthContext';
import { Card, PageHeader, StatusBadge } from '@/components/ui';
import { PublicationsPanel, PublishDialog } from './Publishing';
import type { Channel, Vacancy } from './types';

/** The Publisher's workspace: every publication with per-channel results (REQ 8.4-8.7). */
export default function PublicationsPage() {
  const { can } = useAuth();
  const publisher = can('SOR_PUBLISH');
  const channels = useApi<Channel[]>('/recruitment/publishing/channels');
  const ready = useApi<Vacancy[]>(publisher ? '/recruitment/vacancies' : null, { status: 'OPEN,CLOSED' });
  const [target, setTarget] = useState<Vacancy | null>(null);
  const [key, setKey] = useState(0);
  const publishable = (ready.data ?? []).filter((v) => v.sorStatus === 'APPROVED');

  return (
    <>
      <PageHeader eyebrow="Recruitment" title="Publications"
        subtitle="Approved recruitment information published to the website, applicant portal and official social media" />
      <Card title="Channels">
        <div className="row" style={{ gap: 18, flexWrap: 'wrap' }}>
          {(channels.data ?? []).map((c) => (
            <div key={c.code} className="row" style={{ gap: 6, alignItems: 'center' }} title={c.note}>
              <strong>{c.name}</strong> <StatusBadge status={c.mode} label={c.mode === 'LIVE' ? 'Live' : c.mode === 'SIMULATED' ? 'Simulated' : 'Not configured'} />
            </div>
          ))}
        </div>
      </Card>
      {publisher && publishable.length > 0 && (
        <Card title="Ready to publish">
          <div className="stack" style={{ gap: 6 }}>
            {publishable.map((v) => (
              <div key={v.id} className="row" style={{ gap: 10, alignItems: 'center' }}>
                <span><strong>{v.referenceNo}</strong> — {v.title} · {v.orgUnitName} · SOR {v.sorRef}</span>
                <button className="btn btn-gold btn-sm" onClick={() => setTarget(v)}><Send size={14} /> Publish</button>
              </div>
            ))}
          </div>
        </Card>
      )}
      <PublicationsPanel key={key} canPublish={publisher} onChanged={() => void ready.reload()} />
      {target && <PublishDialog vacancy={target} onClose={() => setTarget(null)} onPublished={() => {
        setTarget(null);
        setKey((k) => k + 1);
        void ready.reload();
      }} />}
    </>
  );
}
