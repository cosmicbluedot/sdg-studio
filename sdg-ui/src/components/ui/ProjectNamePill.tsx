import { Title } from '@mantine/core';
import { Folder } from 'lucide-react';

interface ProjectNamePillProps {
  workspace: string;
}

export function ProjectNamePill({ workspace }: ProjectNamePillProps) {
  return (
    <span className="sdg-project-pill" title={`Project: ${workspace}`}>
      <Folder size={13} className="sdg-project-pill-icon" aria-hidden="true" />
      <span className="sdg-project-pill-name">{workspace}</span>
    </span>
  );
}

interface ProjectPageTitleProps {
  title: string;
  workspace: string;
}

export function ProjectPageTitle({ title, workspace }: ProjectPageTitleProps) {
  return (
    <Title order={4} className="sdg-page-title">
      <span>{title}</span> <ProjectNamePill workspace={workspace} />
    </Title>
  );
}
