import { lazy } from 'react';
import { Briefcase, FileText, Megaphone, ScrollText, Search, Send } from 'lucide-react';
import type { ModuleDef } from '../types';

const VacanciesPage = lazy(() => import('./VacanciesPage'));
const VacancyDetailPage = lazy(() => import('./VacancyDetailPage'));
const ApplicantPage = lazy(() => import('./ApplicantPage'));
const AnnouncementsPage = lazy(() => import('./AnnouncementsPage'));
const LetterTemplatesPage = lazy(() => import('./LetterTemplatesPage'));
const PositionsPage = lazy(() => import('./PositionsPage'));
const SorListPage = lazy(() => import('./SorListPage'));
const SorDetailPage = lazy(() => import('./SorDetailPage'));
const PublicationsPage = lazy(() => import('./PublicationsPage'));

const SOR_READ = ['REC_VIEW', 'SOR_MANAGE', 'SOR_PUBLISH'];

const mod: ModuleDef = {
  key: 'recruitment',
  nav: [
    { path: '/recruitment/positions', label: 'rec.positions', fallback: 'Available positions', icon: Search, section: 'self', order: 60 },
    { path: '/recruitment/vacancies', label: 'rec.vacancies', fallback: 'Recruitment', icon: Briefcase, section: 'talent', order: 10, anyOf: ['REC_VIEW'] },
    { path: '/recruitment/sor', label: 'rec.sor', fallback: 'Schemes of Recruitment', icon: ScrollText, section: 'talent', order: 11, anyOf: SOR_READ },
    { path: '/recruitment/publications', label: 'rec.publications', fallback: 'Publications', icon: Send, section: 'talent', order: 12, anyOf: SOR_READ },
    { path: '/recruitment/announcements', label: 'rec.announcements', fallback: 'Announcements', icon: Megaphone, section: 'talent', order: 13, anyOf: ['REC_VIEW'] },
    { path: '/recruitment/templates', label: 'rec.templates', fallback: 'Letter templates', icon: FileText, section: 'talent', order: 14, anyOf: ['REC_VIEW'] },
  ],
  routes: [
    { path: '/recruitment/positions', element: <PositionsPage /> },
    { path: '/recruitment/vacancies', element: <VacanciesPage />, anyOf: ['REC_VIEW'] },
    { path: '/recruitment/vacancies/:id', element: <VacancyDetailPage />, anyOf: ['REC_VIEW', 'SOR_PUBLISH'] },
    { path: '/recruitment/applicants/:id', element: <ApplicantPage />, anyOf: ['REC_VIEW'] },
    { path: '/recruitment/sor', element: <SorListPage />, anyOf: SOR_READ },
    { path: '/recruitment/sor/:id', element: <SorDetailPage />, anyOf: SOR_READ },
    { path: '/recruitment/publications', element: <PublicationsPage />, anyOf: SOR_READ },
    { path: '/recruitment/announcements', element: <AnnouncementsPage />, anyOf: ['REC_VIEW'] },
    { path: '/recruitment/templates', element: <LetterTemplatesPage />, anyOf: ['REC_VIEW'] },
  ],
  i18n: {
    si: {
      'rec.section': 'බඳවා ගැනීම', 'rec.positions': 'පවතින තනතුරු', 'rec.vacancies': 'බඳවා ගැනීම',
      'rec.announcements': 'නිවේදන', 'rec.templates': 'ලිපි ආකෘති', 'rec.sor': 'බඳවා ගැනීමේ පටිපාටි', 'rec.publications': 'ප්‍රකාශන',
    },
    ta: {
      'rec.section': 'ஆட்சேர்ப்பு', 'rec.positions': 'கிடைக்கும் பதவிகள்', 'rec.vacancies': 'ஆட்சேர்ப்பு',
      'rec.announcements': 'அறிவிப்புகள்', 'rec.templates': 'கடித வார்ப்புருக்கள்', 'rec.sor': 'ஆட்சேர்ப்புத் திட்டங்கள்', 'rec.publications': 'வெளியீடுகள்',
    },
  },
};
export default mod;
