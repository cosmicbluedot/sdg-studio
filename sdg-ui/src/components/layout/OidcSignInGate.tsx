import { Alert, Button, Center, Code, Paper, Stack, Text, Title } from '@mantine/core';
import { LogIn } from 'lucide-react';
import type { AuthMeResponse } from '../../types';
import { BrandMark } from '../ui/BrandMark';

interface OidcSignInGateProps {
  appBrandName: string;
  authMe: AuthMeResponse;
}

export function OidcSignInGate({ appBrandName, authMe }: OidcSignInGateProps) {
  return (
    <Center h="100vh" p="md">
      <Paper withBorder shadow="md" radius="lg" p="xl" maw={440} w="100%">
        <Stack gap="md" align="center" ta="center">
          <BrandMark size={104} />
          <Stack gap={4}>
            <Title order={3}>{appBrandName}</Title>
            <Text size="sm" c="dimmed">
              Enterprise Synthetic Data Generation &amp; PII Masking Platform
            </Text>
          </Stack>
          <Alert color="indigo" variant="light" w="100%" ta="left">
            <Text size="xs">
              Sign in with your organization identity provider (<strong>{authMe.providerName}</strong>).
              Sessions use server-side <Code fz="11px">HttpOnly</Code> cookies with zero tokens stored in
              browser JavaScript.
            </Text>
          </Alert>
          <Button
            component="a"
            href={authMe.loginUrl ?? '/oauth2/authorization/sdg'}
            fullWidth
            size="md"
            color="indigo"
            leftSection={<LogIn size={16} />}
          >
            Sign in with {authMe.providerName}
          </Button>
        </Stack>
      </Paper>
    </Center>
  );
}
