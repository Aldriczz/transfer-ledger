{{/* Labels that never change, for selectors. Call with (list $ $name). */}}
{{- define "ledger.selector" -}}
app.kubernetes.io/name: transfer-ledger
app.kubernetes.io/instance: {{ (index . 0).Release.Name }}
app.kubernetes.io/component: {{ index . 1 }}
{{- end }}

{{- define "ledger.labels" -}}
{{ include "ledger.selector" . }}
app.kubernetes.io/version: {{ (index . 0).Chart.AppVersion | quote }}
app.kubernetes.io/managed-by: {{ (index . 0).Release.Service }}
{{- end }}

{{- define "ledger.image" -}}
{{- $root := index . 0 -}}
{{ $root.Values.image.repository }}/{{ index . 1 }}:{{ required "image.tag is missing: name the version to install, for example --set image.tag=<commit>" $root.Values.image.tag }}
{{- end }}

{{/* What every pod has in common: no rights in the cluster, an ordinary user, nothing that can be changed. */}}
{{- define "ledger.podSecurity" -}}
{{- with .Values.image.pullSecrets }}
imagePullSecrets: {{ toJson . }}
{{- end }}
# The services never call the Kubernetes API.
automountServiceAccountToken: false
# Without this, a Service named "kafka" would add KAFKA_* variables to the pod.
enableServiceLinks: false
securityContext:
  runAsNonRoot: true
  runAsUser: 10001
  runAsGroup: 10001
  # Lets that user read the signing keys.
  fsGroup: 10001
  seccompProfile: {type: RuntimeDefault}
{{- end }}

{{- define "ledger.containerSecurity" -}}
allowPrivilegeEscalation: false
readOnlyRootFilesystem: true
capabilities: {drop: ["ALL"]}
{{- end }}
