import { ActionIcon, Box, Drawer, Group, Stack, Text } from '@mantine/core';
import { X } from 'lucide-react';
import { type ReactNode, useId } from 'react';

export type StudioDrawerTier = 'narrow' | 'medium' | 'wide';

const TIER_WIDTHS: Record<StudioDrawerTier, string> = {
  narrow: 'min(480px, 100vw)',
  medium: 'min(640px, 100vw)',
  wide: 'min(860px, 100vw)',
};

export interface StudioDrawerProps {
  opened: boolean;
  onClose: () => void;
  title: ReactNode;
  subtitle?: ReactNode;
  icon?: ReactNode;
  badge?: ReactNode;
  headerActions?: ReactNode;
  tier?: StudioDrawerTier;
  footer?: ReactNode;
  children: ReactNode;
  bodyPadding?: string | number;
  fillHeight?: boolean;
  closeOnEscape?: boolean;
  withOverlay?: boolean;
  zIndex?: number;
}

/**
 * Standardized Right-Side Slide-Over Drawer enforcing SDG Studio's 3-tier Surface Grammar:
 * - narrow (480px): focused authoring & config forms
 * - medium (640px): accelerators, scopes, & provisioning workflows
 * - wide (860px): split-pane builders, diffs, dry-run & artifact previews
 */
export function StudioDrawer({
  opened,
  onClose,
  title,
  subtitle,
  icon,
  badge,
  headerActions,
  tier = 'narrow',
  footer,
  children,
  bodyPadding = 'var(--mantine-spacing-md)',
  fillHeight = false,
  closeOnEscape = true,
  withOverlay = true,
  zIndex,
}: StudioDrawerProps) {
  const titleId = useId();
  return (
    <Drawer
      opened={opened}
      onClose={onClose}
      position="right"
      size={TIER_WIDTHS[tier]}
      withCloseButton={false}
      padding={0}
      closeOnEscape={closeOnEscape}
      withOverlay={withOverlay}
      lockScroll={withOverlay}
      trapFocus={withOverlay}
      styles={withOverlay ? undefined : { inner: { pointerEvents: 'none' }, content: { pointerEvents: 'auto' } }}
      zIndex={zIndex}
      aria-labelledby={titleId}
      classNames={{ body: 'sdg-drawer-shell', content: 'sdg-drawer-content' }}
    >
      <div className="sdg-drawer-header">
        <Group justify="space-between" align="flex-start" wrap="nowrap" gap="sm">
          <Stack gap={2} style={{ flex: 1, minWidth: 0 }}>
            <Group gap="xs" wrap="wrap" align="center">
              {icon}
              {typeof title === 'string' ? (
                <Text id={titleId} size="sm" fw={700} style={{ letterSpacing: '-0.01em' }}>
                  {title}
                </Text>
              ) : (
                <span id={titleId} style={{ minWidth: 0 }}>
                  {title}
                </span>
              )}
              {badge}
            </Group>
            {subtitle && (
              <Text size="xs" c="dimmed">
                {subtitle}
              </Text>
            )}
          </Stack>
          <Group gap="xs" wrap="nowrap" style={{ flexShrink: 0 }}>
            {headerActions}
            <ActionIcon size="sm" variant="subtle" color="gray" aria-label="Close drawer" onClick={onClose}>
              <X size={15} />
            </ActionIcon>
          </Group>
        </Group>
      </div>

      <Box className={fillHeight ? 'sdg-drawer-body sdg-drawer-body-fill' : 'sdg-drawer-body'} p={bodyPadding}>
        {children}
      </Box>

      {footer && <div className="sdg-drawer-footer">{footer}</div>}
    </Drawer>
  );
}
