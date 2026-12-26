import '@fontsource-variable/inter';
import '@fontsource-variable/jetbrains-mono';
import { createTheme, type MantineColorsTuple, MantineProvider } from '@mantine/core';
import { Notifications, notifications } from '@mantine/notifications';
import { QueryClientProvider } from '@tanstack/react-query';
import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import '@mantine/core/styles.css';
import '@mantine/notifications/styles.css';
import './styles.css';
import { App } from './App';
import { ErrorBoundary } from './components/ErrorBoundary';
import { queryClient } from './queryClient';

window.addEventListener('unhandledrejection', (event) => {
  const msg = event.reason instanceof Error ? event.reason.message : String(event.reason ?? 'Unexpected async error');
  notifications.show({
    title: 'Unexpected Error',
    message: msg,
    color: 'red',
  });
});

// Monochrome Slate/Zinc scale (85%+ of the UI)
const zinc: MantineColorsTuple = [
  '#fafafa',
  '#f4f4f5',
  '#e4e4e7',
  '#d4d4d8',
  '#a1a1aa',
  '#71717a',
  '#52525b',
  '#3f3f46',
  '#27272a',
  '#09090b',
];

const darkSlate: MantineColorsTuple = [
  '#f4f4f5',
  '#d4d4d8',
  '#a1a1aa',
  '#71717a',
  '#2e323d',
  '#232732',
  '#181b22',
  '#111318',
  '#0e1015',
  '#0a0b0e',
];

// Primary accent: Electric Indigo (#4F46E5) — WCAG 2.1 AA >= 4.5:1 across Light & Dark filled/light states
const indigoAccent: MantineColorsTuple = [
  '#eef2ff',
  '#e0e7ff',
  '#c7d2fe',
  '#a5b4fc',
  '#818cf8',
  '#5548e8',
  '#4f46e5',
  '#4338ca',
  '#3730a3',
  '#312e81',
];

// Semantic Success / Verified / Live: Emerald (shade 6 #065f46 gives >= 6.1:1 light badge & 7.68:1 filled)
const emerald: MantineColorsTuple = [
  '#ecfdf5',
  '#d1fae5',
  '#a7f3d0',
  '#6ee7b7',
  '#34d399',
  '#059669',
  '#065f46',
  '#064e3b',
  '#022c22',
  '#011f18',
];

// Semantic Warning / Draft / PII / Pending: Amber (shade 6 #a14908 gives 5.23:1 light badge & 6.05:1 filled)
const amber: MantineColorsTuple = [
  '#fffbeb',
  '#fef3c7',
  '#fde68a',
  '#fcd34d',
  '#fbbf24',
  '#d97706',
  '#a14908',
  '#92400e',
  '#78350f',
  '#451a03',
];

// Semantic Danger / Error / Destructive: Rose (shade 6 #be123c gives 5.28:1 light badge & 6.29:1 filled)
const rose: MantineColorsTuple = [
  '#fff1f2',
  '#ffe4e6',
  '#fecdd3',
  '#fda4af',
  '#fb7185',
  '#e11d48',
  '#be123c',
  '#9f1239',
  '#881337',
  '#4c0519',
];

const theme = createTheme({
  primaryColor: 'indigo',
  primaryShade: { light: 6, dark: 6 },
  defaultRadius: 'md',
  colors: {
    gray: zinc,
    dark: darkSlate,
    indigo: indigoAccent,
    teal: emerald,
    orange: amber,
    red: rose,
  },
  fontFamily:
    '"Inter Variable", Inter, -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, Helvetica, Arial, sans-serif',
  fontFamilyMonospace:
    '"JetBrains Mono Variable", "JetBrains Mono", ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace',
  headings: {
    fontWeight: '600',
    fontFamily:
      '"Inter Variable", Inter, -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, Helvetica, Arial, sans-serif',
  },
  components: {
    NavLink: {
      defaultProps: {
        style: { borderRadius: 6 },
      },
    },
    Button: {
      defaultProps: {
        fw: 500,
      },
    },
    Badge: {
      defaultProps: {
        radius: 'sm',
        fw: 500,
      },
      styles: {
        root: {
          textTransform: 'none',
          letterSpacing: '0em',
        },
      },
    },
    Card: {
      defaultProps: {
        radius: 'md',
      },
    },
    CloseButton: {
      defaultProps: {
        'aria-label': 'Close',
      },
    },
  },
});

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <QueryClientProvider client={queryClient}>
      <MantineProvider theme={theme} defaultColorScheme="light">
        <Notifications position="top-right" />
        <ErrorBoundary scopeLabel="SDG Studio">
          <App />
        </ErrorBoundary>
      </MantineProvider>
    </QueryClientProvider>
  </StrictMode>
);
