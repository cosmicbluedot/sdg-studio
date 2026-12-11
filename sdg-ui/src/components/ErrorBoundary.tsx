import { Component, type ErrorInfo, type ReactNode } from 'react';
import { Alert, Button, Code, Group, Paper, Stack, Text, Title } from '@mantine/core';
import { AlertTriangle, RefreshCw, RotateCcw } from 'lucide-react';

interface ErrorBoundaryProps {
  children: ReactNode;
  scopeLabel?: string;
  resetKey?: string;
  onReset?: () => void;
}

interface ErrorBoundaryState {
  hasError: boolean;
  error: Error | null;
}

/**
 * React Error Boundary ensuring unexpected rendering errors never white-screen SDG Studio.
 * Displays a clean, actionable recovery panel with the error summary and one-click reset.
 */
export class ErrorBoundary extends Component<ErrorBoundaryProps, ErrorBoundaryState> {
  constructor(props: ErrorBoundaryProps) {
    super(props);
    this.state = { hasError: false, error: null };
  }

  static getDerivedStateFromError(error: Error): ErrorBoundaryState {
    return { hasError: true, error };
  }

  componentDidCatch(error: Error, info: ErrorInfo) {
    console.error(`[SDG ErrorBoundary:${this.props.scopeLabel ?? 'app'}]`, error, info.componentStack);
  }

  componentDidUpdate(prevProps: ErrorBoundaryProps) {
    if (this.state.hasError && prevProps.resetKey !== this.props.resetKey) {
      this.setState({ hasError: false, error: null });
    }
  }

  private handleReset = () => {
    this.setState({ hasError: false, error: null });
    this.props.onReset?.();
  };

  render() {
    if (!this.state.hasError) {
      return this.props.children;
    }

    return (
      <Paper withBorder p="xl" radius="md" shadow="xs" maw={760} mx="auto" my="xl">
        <Stack gap="md">
          <Alert color="red" icon={<AlertTriangle size={18} />} title="Something went wrong in this view">
            <Text size="sm">
              {this.props.scopeLabel
                ? `The "${this.props.scopeLabel}" panel encountered an unexpected rendering error. Your saved project configuration is safe.`
                : 'SDG Studio encountered an unexpected rendering error. Your saved workspaces and configurations are safe.'}
            </Text>
          </Alert>

          {this.state.error && (
            <Stack gap={4}>
              <Title order={6} c="dimmed">
                Error Details
              </Title>
              <Code block>{this.state.error.message || String(this.state.error)}</Code>
            </Stack>
          )}

          <Group justify="flex-end" gap="xs">
            <Button
              variant="default"
              size="xs"
              leftSection={<RotateCcw size={14} />}
              onClick={this.handleReset}
            >
              Recover View
            </Button>
            <Button
              color="indigo"
              size="xs"
              leftSection={<RefreshCw size={14} />}
              onClick={() => window.location.reload()}
            >
              Reload Studio
            </Button>
          </Group>
        </Stack>
      </Paper>
    );
  }
}
