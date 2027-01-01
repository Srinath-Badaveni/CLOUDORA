/**
 * Hybrid AI Provider Abstraction (Local-First + Optional Cloud AI).
 * - LocalAIProvider runs 100% locally with zero external API calls.
 * - CloudAIProvider requires explicit user consent, minimizes context,
 *   strips encryption keys/secrets, and enforces token budgets.
 */

const SECRET_KEY_PATTERN = /(ark|vrk|fek|mek|master_?key|private_?key|secret|password|passphrase|session_?token|api_?key|bearer\s+[a-z0-9._-]+)/gi;

export class ContextPolicy {
  static sanitizeText(input = '') {
    return String(input || '').replace(SECRET_KEY_PATTERN, '[REDACTED]');
  }

  static sanitizeContext(items = [], { maxItems = 12, maxCharsPerItem = 220 } = {}) {
    if (!Array.isArray(items)) return [];
    return items.slice(0, maxItems).map((item) => ({
      id: String(item.id || ''),
      sourceType: String(item.sourceType || 'record'),
      title: ContextPolicy.sanitizeText(item.title || '').slice(0, maxCharsPerItem),
      subtitle: ContextPolicy.sanitizeText(item.subtitle || '').slice(0, 140),
      ref: item.ref || null,
      score: typeof item.score === 'number' ? item.score : 0.5,
    }));
  }
}

export class TokenBudgetManager {
  constructor({ maxTokensPerRequest = 2048, dailyCloudBudgetTokens = 50000 } = {}) {
    this.maxTokensPerRequest = maxTokensPerRequest;
    this.dailyCloudBudgetTokens = dailyCloudBudgetTokens;
    this.usageByUser = new Map();
  }

  estimateTokens(text = '') {
    return Math.ceil(String(text || '').length / 4);
  }

  canSpend(userId, estimatedTokens) {
    const today = new Date().toISOString().slice(0, 10);
    const key = `${userId}:${today}`;
    const used = this.usageByUser.get(key) || 0;
    return used + estimatedTokens <= this.dailyCloudBudgetTokens && estimatedTokens <= this.maxTokensPerRequest;
  }

  recordSpend(userId, tokens) {
    const today = new Date().toISOString().slice(0, 10);
    const key = `${userId}:${today}`;
    this.usageByUser.set(key, (this.usageByUser.get(key) || 0) + Math.max(0, Number(tokens) || 0));
  }
}

export class AIProvider {
  constructor(name, isCloud = false) {
    this.name = name;
    this.isCloud = isCloud;
  }

  async classifyIntent(_text, _context = {}) {
    throw new Error('Not implemented');
  }

  async generateResponse(_input) {
    throw new Error('Not implemented');
  }
}

export class LocalAIProvider extends AIProvider {
  constructor() {
    super('cloudora-local-v1', false);
  }

  async classifyIntent(text, context = {}) {
    const q = String(text || '').trim().toLowerCase();
    const entities = {
      location: null,
      mediaKind: null,
      year: null,
      relativeRange: null,
      extension: null,
      project: null,
    };

    const yearMatch = /\b(20\d{2})\b/.exec(q);
    if (yearMatch) entities.year = Number(yearMatch[1]);
    if (q.includes('last month')) entities.relativeRange = 'last_month';
    else if (q.includes('last week')) entities.relativeRange = 'last_week';
    else if (q.includes('this week') || q.includes('plan my week')) entities.relativeRange = 'this_week';

    if (/\bvideos?\b/.test(q)) entities.mediaKind = 'video';
    else if (/\bphotos?|pictures?|images?\b/.test(q)) entities.mediaKind = 'photo';
    else if (/\bpdfs?|documents?|docs?\b/.test(q)) entities.mediaKind = 'document';

    if (/\bpdf\b/.test(q)) entities.extension = 'pdf';

    const fromMatch = /\b(?:from|in|at)\s+([a-z][a-z0-9_-]{2,24})\b/i.exec(q);
    if (fromMatch && !['last', 'the', 'my', 'this', 'cloudora', 'your', 'our'].includes(fromMatch[1].toLowerCase())) {
      entities.location = fromMatch[1];
    } else if (context.lastLocation && (entities.mediaKind || /\bonly show\b|\bfilter\b|\bthose\b/.test(q))) {
      entities.location = context.lastLocation;
    }

    if (q.includes('final-year project') || q.includes('final year project')) {
      entities.project = 'final-year project';
    } else if (q.includes('cloudora')) {
      entities.project = 'cloudora';
    }

    let intent = 'GENERAL_CONVERSATION';
    let namespace = 'media';
    let isDestructive = false;

    if (/\b(delete|remove|wipe|revoke)\b/.test(q)) {
      intent = 'DESTRUCTIVE_ACTION';
      isDestructive = true;
      namespace = q.includes('capsule') ? 'capsule' : q.includes('device') ? 'devices' : 'storage';
    } else if (/\b(when |every sunday|every day|automate|rule)\b/.test(q)) {
      intent = 'CREATE_AUTOMATION';
      namespace = 'automation';
    } else if (/\b(create|make|build).*\bcapsule\b|\bfuture memory capsule\b/.test(q)) {
      intent = 'CAPSULE_CREATE';
      namespace = 'capsule';
    } else if (/\b(capsule|future memory|upcoming unlock)\b/.test(q)) {
      intent = 'CAPSULE_QUERY';
      namespace = 'capsule';
    } else if (/\bduplicate\b/.test(q)) {
      intent = 'FIND_DUPLICATES';
      namespace = 'media';
    } else if (/\b(storage|space|backup|failed upload|failed|provider)\b/.test(q)) {
      intent = 'STORAGE_STATUS';
      namespace = 'storage';
    } else if (/\b(device|phone|agent|online|battery|latest backup)\b/.test(q)) {
      intent = 'DEVICE_STATUS';
      namespace = 'devices';
    } else if (/\b(trip|travel|summary|what did i do|memories|activity|highlights)\b/.test(q)) {
      intent = 'TIMELINE_SUMMARY';
      namespace = 'timeline';
    } else if (/\b(plan my week|todo|task|reminder|schedule)\b/.test(q)) {
      intent = 'PRODUCTIVITY_PLAN';
      namespace = 'productivity';
    } else if (/\b(pdf|document|project|file|download|organize)\b/.test(q)) {
      intent = 'FILE_SEARCH';
      namespace = 'documents';
    } else if (/\b(photo|video|only show)\b/.test(q)) {
      intent = 'MEDIA_SEARCH';
      namespace = 'media';
    } else if (/\b(remember|discussed|memory)\b/.test(q)) {
      intent = 'MEMORY_RECALL';
      namespace = 'timeline';
    } else if (/\b(help me with everything)\b/.test(q)) {
      intent = 'HOLISTIC_BRIEFING';
      namespace = 'timeline';
    }

    return { intent, namespace, isDestructive, entities, provider: this.name };
  }

  async generateResponse({
    userText,
    intent,
    retrievedItems = [],
    actions = [],
    memories = [],
    unknownReason = '',
  }) {
    if (unknownReason) {
      return {
        text: unknownReason,
        grounding: 'unknown',
        provider: this.name,
        isCloud: false,
      };
    }

    const pendingApproval = actions.filter((a) => a.status === 'WAITING_FOR_APPROVAL');
    if (pendingApproval.length > 0) {
      const names = pendingApproval.map((a) => a.tool_name).join(', ');
      return {
        text: `Action (${names}) requires your explicit approval before execution. Review and approve or reject the action card below.`,
        grounding: 'verified_policy',
        provider: this.name,
        isCloud: false,
      };
    }

    if (retrievedItems.length === 0 && memories.length === 0) {
      return {
        text: `I checked your authorized Cloudora records for "${ContextPolicy.sanitizeText(userText)}", but could not find matching items. Nothing was fabricated.`,
        grounding: 'unknown',
        provider: this.name,
        isCloud: false,
      };
    }

    const lines = [];
    if (retrievedItems.length > 0) {
      lines.push(`Verified Cloudora records (${retrievedItems.length}) for ${intent.replace(/_/g, ' ').toLowerCase()}:`);
      retrievedItems.slice(0, 6).forEach((r, idx) => {
        const sub = r.subtitle ? ` — ${r.subtitle}` : '';
        lines.push(`${idx + 1}. [${r.sourceType}] ${r.title}${sub}`);
      });
    }
    if (memories.length > 0) {
      lines.push('');
      lines.push(`Relevant personal memory (${memories.length}):`);
      memories.slice(0, 3).forEach((m, idx) => {
        lines.push(`${idx + 1}. [${m.category}] ${m.encrypted_summary}`);
      });
    }

    return {
      text: lines.join('\n'),
      grounding: retrievedItems.length > 0 ? 'verified_personal_records' : 'retrieved_memory',
      provider: this.name,
      isCloud: false,
    };
  }
}

export class CloudAIProvider extends AIProvider {
  constructor({ endpoint = process.env.CLOUDORA_CLOUD_AI_ENDPOINT || '', apiKey = process.env.CLOUDORA_CLOUD_AI_KEY || '' } = {}) {
    super('cloudora-cloud-optin-v1', true);
    this.endpoint = endpoint;
    this.apiKey = apiKey;
    this.localFallback = new LocalAIProvider();
  }

  isConfigured() {
    return Boolean(this.endpoint && this.apiKey);
  }

  async classifyIntent(text, context = {}) {
    // Classification stays local-first to avoid unnecessary cloud calls
    return this.localFallback.classifyIntent(text, context);
  }

  async generateResponse(input) {
    if (!this.isConfigured()) {
      const localRes = await this.localFallback.generateResponse(input);
      return { ...localRes, note: 'Cloud AI endpoint not configured; answered locally.' };
    }
    const sanitizedItems = ContextPolicy.sanitizeContext(input.retrievedItems || []);
    const sanitizedText = ContextPolicy.sanitizeText(input.userText || '');
    try {
      const controller = new AbortController();
      const timer = setTimeout(() => controller.abort(), 8000);
      const res = await fetch(this.endpoint, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Authorization: `Bearer ${this.apiKey}`,
        },
        body: JSON.stringify({
          prompt: sanitizedText,
          intent: input.intent,
          context: sanitizedItems,
        }),
        signal: controller.signal,
      });
      clearTimeout(timer);
      if (!res.ok) throw new Error(`Cloud AI HTTP ${res.status}`);
      const data = await res.json();
      if (!data?.text) throw new Error('Empty Cloud AI response');
      return {
        text: ContextPolicy.sanitizeText(data.text),
        grounding: 'cloud_assisted_verified_context',
        provider: this.name,
        isCloud: true,
      };
    } catch {
      return this.localFallback.generateResponse(input);
    }
  }
}

export class ModelRouter {
  constructor() {
    this.local = new LocalAIProvider();
    this.cloud = new CloudAIProvider();
    this.budget = new TokenBudgetManager();
  }

  selectProvider({ userId = 'anon', cloudAiConsent = false, estimatedTokens = 256 } = {}) {
    if (cloudAiConsent && this.cloud.isConfigured() && this.budget.canSpend(userId, estimatedTokens)) {
      this.budget.recordSpend(userId, estimatedTokens);
      return { provider: this.cloud, mode: 'cloud_opt_in' };
    }
    return {
      provider: this.local,
      mode: cloudAiConsent ? 'local_fallback_no_cloud_key' : 'local_only',
    };
  }
}
