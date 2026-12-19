{{/*
Expand the name of the chart.
*/}}
{{- define "sdg-studio.name" -}}
{{- default .Chart.Name .Values.nameOverride | trunc 63 | trimSuffix "-" }}
{{- end }}

{{/*
Create a default fully qualified app name.
We truncate at 63 chars because some Kubernetes name fields are limited to this (by the DNS naming spec).
*/}}
{{- define "sdg-studio.fullname" -}}
{{- if .Values.fullnameOverride }}
{{- .Values.fullnameOverride | trunc 63 | trimSuffix "-" }}
{{- else }}
{{- $name := default .Chart.Name .Values.nameOverride }}
{{- if contains $name .Release.Name }}
{{- .Release.Name | trunc 63 | trimSuffix "-" }}
{{- else }}
{{- printf "%s-%s" .Release.Name $name | trunc 63 | trimSuffix "-" }}
{{- end }}
{{- end }}
{{- end }}

{{/*
Create chart name and version as used by the chart label.
*/}}
{{- define "sdg-studio.chart" -}}
{{- printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" | trunc 63 | trimSuffix "-" }}
{{- end }}

{{/*
Common labels.
*/}}
{{- define "sdg-studio.labels" -}}
helm.sh/chart: {{ include "sdg-studio.chart" . }}
{{ include "sdg-studio.selectorLabels" . }}
{{- if .Chart.AppVersion }}
app.kubernetes.io/version: {{ .Chart.AppVersion | quote }}
{{- end }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
{{- end }}

{{/*
Selector labels.
*/}}
{{- define "sdg-studio.selectorLabels" -}}
app.kubernetes.io/name: {{ include "sdg-studio.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end }}

{{/*
Create the name of the ServiceAccount to use.
*/}}
{{- define "sdg-studio.serviceAccountName" -}}
{{- if .Values.serviceAccount.create }}
{{- default (include "sdg-studio.fullname" .) .Values.serviceAccount.name }}
{{- else }}
{{- default "default" .Values.serviceAccount.name }}
{{- end }}
{{- end }}

{{/*
Container image reference.
*/}}
{{- define "sdg-studio.image" -}}
{{- printf "%s:%s" .Values.image.repository (default .Chart.AppVersion .Values.image.tag) }}
{{- end }}

{{/*
Render SecretKeyRef-backed environment variables for sensitive credentials and keys.
*/}}
{{- define "sdg-studio.secretEnv" -}}
{{- if and (eq .Values.auth.mode "oidc") .Values.auth.oidc.existingSecret }}
- name: SDG_OIDC_CLIENT_SECRET
  valueFrom:
    secretKeyRef:
      name: {{ .Values.auth.oidc.existingSecret | quote }}
      key: {{ .Values.auth.oidc.clientSecretKey | quote }}
{{- end }}
{{- if and (ne .Values.storage.mode "filesystem") .Values.storage.metaDb.existingSecret }}
- name: SDG_META_DB_PASSWORD
  valueFrom:
    secretKeyRef:
      name: {{ .Values.storage.metaDb.existingSecret | quote }}
      key: {{ .Values.storage.metaDb.passwordKey | quote }}
{{- end }}
{{- if and (eq .Values.artifacts.backend "s3") .Values.artifacts.s3.existingSecret }}
- name: SDG_S3_ACCESS_KEY
  valueFrom:
    secretKeyRef:
      name: {{ .Values.artifacts.s3.existingSecret | quote }}
      key: {{ .Values.artifacts.s3.accessKeyKey | quote }}
- name: SDG_S3_SECRET_KEY
  valueFrom:
    secretKeyRef:
      name: {{ .Values.artifacts.s3.existingSecret | quote }}
      key: {{ .Values.artifacts.s3.secretKeyKey | quote }}
{{- if .Values.artifacts.s3.sessionTokenKey }}
- name: SDG_S3_SESSION_TOKEN
  valueFrom:
    secretKeyRef:
      name: {{ .Values.artifacts.s3.existingSecret | quote }}
      key: {{ .Values.artifacts.s3.sessionTokenKey | quote }}
{{- end }}
{{- end }}
{{- if .Values.secrets.existingSecret }}
{{- if .Values.secrets.maskSecretKey }}
- name: SDG_MASK_SECRET
  valueFrom:
    secretKeyRef:
      name: {{ .Values.secrets.existingSecret | quote }}
      key: {{ .Values.secrets.maskSecretKey | quote }}
      optional: true
{{- end }}
{{- if .Values.secrets.encryptionKeyKey }}
- name: SDG_ENCRYPTION_KEY
  valueFrom:
    secretKeyRef:
      name: {{ .Values.secrets.existingSecret | quote }}
      key: {{ .Values.secrets.encryptionKeyKey | quote }}
      optional: true
{{- end }}
{{- end }}
{{- if and .Values.secrets.vault.addr .Values.secrets.vault.existingSecret }}
- name: SDG_VAULT_TOKEN
  valueFrom:
    secretKeyRef:
      name: {{ .Values.secrets.vault.existingSecret | quote }}
      key: {{ .Values.secrets.vault.tokenKey | quote }}
{{- end }}
{{- if and .Values.secrets.awsSecrets.enabled .Values.secrets.awsSecrets.existingSecret }}
- name: SDG_AWS_SECRETS_ACCESS_KEY
  valueFrom:
    secretKeyRef:
      name: {{ .Values.secrets.awsSecrets.existingSecret | quote }}
      key: {{ .Values.secrets.awsSecrets.accessKeyKey | quote }}
- name: SDG_AWS_SECRETS_SECRET_KEY
  valueFrom:
    secretKeyRef:
      name: {{ .Values.secrets.awsSecrets.existingSecret | quote }}
      key: {{ .Values.secrets.awsSecrets.secretKeyKey | quote }}
{{- if .Values.secrets.awsSecrets.sessionTokenKey }}
- name: SDG_AWS_SECRETS_SESSION_TOKEN
  valueFrom:
    secretKeyRef:
      name: {{ .Values.secrets.awsSecrets.existingSecret | quote }}
      key: {{ .Values.secrets.awsSecrets.sessionTokenKey | quote }}
{{- end }}
{{- end }}
{{- if .Values.redis.existingSecret }}
- name: SDG_REDIS_URL
  valueFrom:
    secretKeyRef:
      name: {{ .Values.redis.existingSecret | quote }}
      key: {{ .Values.redis.urlKey | quote }}
{{- end }}
{{- end }}
