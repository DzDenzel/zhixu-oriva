/** Contracts v2 and v3. The host boundary accepts and returns JSON strings only. */
export type JsonValue = null | boolean | number | string | JsonValue[] | JsonObject;
export interface JsonObject { [key: string]: JsonValue; }
export type ReportPeriod = 'day' | 'week' | 'month';
export type RuntimeCapability = 'OVERLAY' | 'HOME' | 'HAPTIC' | 'FEEDBACK' | 'QUERY_TODAY' | 'QUERY_PLAN' | 'QUERY_REPORT' | 'STORAGE';
export type SystemCapability = 'USAGE_STATS' | 'ACCESSIBILITY' | 'DND' | 'NOTIFICATIONS' | 'LOCATION';
export type Capability = RuntimeCapability | SystemCapability;
export type MessageRequest =
  | { op: 'query.today'; args: { date?: string } }
  | { op: 'query.plan'; args: { id: number } }
  | { op: 'query.report'; args: { period: ReportPeriod } }
  | { op: 'overlay'; args: { text: string; displayMillis?: number } }
  | { op: 'home' | 'haptic'; args: Record<string, never> }
  | { op: 'feedback'; args: { code: string } }
  | { op: 'storage.get' | 'storage.remove'; args: { key: string } }
  | { op: 'storage.set'; args: { key: string; value: string } }
  | { op: 'storage.list'; args: { prefix?: string } };
export type MessageResponse = { ok: true; data: JsonValue } | { ok: false; error: string };
export interface Host { postMessage(requestJSON: string): string; }
export interface TodayPlan { id: number; name: string; enabled: boolean; inWindow: boolean; remainingMinutes: number; }
/** Shares the host AssistantSnapshot projection; no SDK aggregation or network access. */
export interface TodaySnapshot {
  today: string; arrangements: string[]; plans: TodayPlan[];
  continuousDays?: number | null; todayUnlocks?: number | null;
}
export interface StorageEntry { key: string; value: string; }
export interface HostClient {
  request(request: MessageRequest): JsonValue;
  overlay(text: string, displayMillis?: number): JsonValue;
  home(): JsonValue; haptic(): JsonValue; feedback(code: string): JsonValue;
  query: {
    today(date?: string): TodaySnapshot | null;
    plan(id: number): JsonObject | null;
    report(period: ReportPeriod): JsonObject | null;
  };
  /** Requires STORAGE. The host always supplies the plugin namespace. */
  storage: {
    get(key: string): { value: string | null };
    set(key: string, value: string): { ok: true };
    remove(key: string): { ok: true };
    list(prefix?: string): { items: StorageEntry[] };
  };
}
/** Includes host refusals, malformed responses and invalid client arguments. */
export class HostError extends Error { constructor(message: string); }
export function createHost(host: Host): HostClient;
interface ContributionBase { id: string; shapeVersion?: 1; }
export type ExtensionSlot = 'today.section' | 'nav.extension';
export type PluginSlot = 'plan.detail.protection' | 'plan.edit.configuration' | ExtensionSlot | 'assistant.tool';
export interface StatusLine extends ContributionBase {
  kind: 'StatusLine'; slot: 'plan.detail.protection'; text: string; tone?: 'neutral' | 'active' | 'warn';
  requiresCapability?: SystemCapability; unavailableText?: string;
}
export interface ActionRow extends ContributionBase {
  kind: 'ActionRow'; slot: 'plan.detail.protection'; label: string; actionId: string; input?: 'NONE' | 'APPLICATION_SINGLE';
}
export interface AssistantTool extends ContributionBase {
  kind: 'AssistantTool'; slot: 'assistant.tool'; toolName: string; label: string;
  description: string; actionId: string; hints?: string[];
}
export interface CapabilityRequest extends ContributionBase {
  kind: 'CapabilityRequest'; slot: 'plan.detail.protection'; reason: string; capabilityId: SystemCapability; actionId: string;
}
interface FieldBase { id: string; label: string; onEvent: string; }
export type FormField = (FieldBase & { kind: 'switch'; value: boolean }) |
  (FieldBase & { kind: 'text'; value: string }) |
  (FieldBase & { kind: 'choice'; value: string; options: { value: string; label: string }[] });
export interface FormSection extends ContributionBase {
  kind: 'FormSection'; slot: 'plan.edit.configuration'; title: string; fields: FormField[];
}
interface ItemAction { actionLabel?: string; actionPayload?: string; }
interface BadgeContent { text: string; tone?: 'neutral' | 'active' | 'warn'; }
export interface Checklist extends ContributionBase {
  kind: 'Checklist'; slot: ExtensionSlot; title: string;
  items: (ItemAction & { id: string; text: string; checked: boolean })[];
  allowAdd: boolean; toggleEvent: string; addEvent: string; deleteEvent?: string;
  itemActionEvent?: string; badge?: BadgeContent | null;
}
export interface QuickCapture extends ContributionBase {
  kind: 'QuickCapture'; slot: ExtensionSlot; placeholder: string; submitLabel: string; submitEvent: string;
}
export interface NoteCards extends ContributionBase {
  kind: 'NoteCards'; slot: ExtensionSlot; title?: string;
  notes: (ItemAction & { id: string; text: string; pinned?: boolean; meta?: string })[];
  pinEvent?: string; deleteEvent?: string; itemActionEvent?: string;
}
export interface Badge extends ContributionBase, BadgeContent { kind: 'Badge'; slot: ExtensionSlot; }
type LegacyContribution = StatusLine | ActionRow | CapabilityRequest | FormSection;
export type PluginContribution = LegacyContribution | AssistantTool | Checklist | QuickCapture | NoteCards | Badge;
export interface PluginManifest {
  id: string; name: string; version: string; contractVersion: 2 | 3; type: 'js'; entryPoint: string;
  sourceId: string; sourceType: 'OFFICIAL' | 'THIRD_PARTY'; requiredCapabilities: Capability[];
  description?: string; contributions?: PluginContribution[];
}
export interface PluginEvent {
  kind?: 'load' | 'action' | 'decision' | 'assistant'; planId?: number; actionId?: string; fieldId?: string | null;
  /** v3 display and action context. */
  slot?: PluginSlot;
  queryText?: string; itemId?: string; payload?: string;
  configuration?: Record<string, string>;
  /** Form callbacks serialize switch booleans as 'true'/'false'; other values remain strings. */
  value?: string | null; packageName?: string | null; appName?: string | null;
  shouldTrack?: boolean; activeUntilMillis?: number;
}
export interface PluginResult {
  message: string;
  snapshot?: TodaySnapshot | null;
  /** Live UI contributions returned after load or an action. */
  contributions?: PluginContribution[] | null;
  draftPlan?: { title: string } | null;
}
export type PluginEntry = (event: PluginEvent, host: Host) => PluginResult;
