/*
 * Quantum ACL Client Library (Framework-native, zero external UI framework dependencies)
 *
 * Served statically by Quarkus at:
 *   GET /security/acl-client.js
 *
 * Decisions only choose what to show; the backend enforces every request.
 *
 * Supports:
 *   - Case-insensitive evaluation over POST /system/permissions/check-with-index snapshots
 *   - Strict fail-closed decisions (decideStrict -> ALLOW | DENY | ASK_SERVER)
 *   - Mixed-DataDomain page checks (canInAnyDataDomain / matchingDataDomainScopes):
 *     "Does the user have permission on at least 1 DataDomain?"
 *   - Per-row UIActionList helpers (canRowAction / enabledRowActions) for mixed-DataDomain
 *     collections populated by repo.fillUIActions(collection)
 *   - Page Intention & UI navigation helpers (canExpr, canEnterPage, canAfford,
 *     filterNavItems, explainPageAccess) matching Quantum's PageIntention / PermissionExpr JSON
 *   - Response interpreters for /check, /fd/evaluate, and /pages/evaluate
 */

(function (root, factory) {
  if (typeof define === 'function' && define.amd) {
    define([], factory);
  } else if (typeof module === 'object' && module.exports) {
    module.exports = factory();
  } else {
    root.ACLClient = factory();
  }
}(typeof self !== 'undefined' ? self : this, function () {
  'use strict';

  function normPart(x) {
    return (x === undefined || x === null || String(x).trim() === '')
      ? '*'
      : String(x).trim().toLowerCase();
  }

  function scopeKeyFromDataDomain(dataDomain) {
    const dd = dataDomain || {};
    return `org=${normPart(dd.orgRefName)}|acct=${normPart(dd.accountNumber)}|tenant=${normPart(dd.tenantId)}|seg=${normPart(dd.dataSegment)}|owner=${normPart(dd.ownerId)}`;
  }

  function parseScopeKey(key) {
    if (!key || typeof key !== 'string') return null;
    const obj = {};
    const parts = key.toLowerCase().split('|');
    for (const p of parts) {
      const idx = p.indexOf('=');
      if (idx <= 0) return null;
      const k = p.slice(0, idx).trim();
      const v = p.slice(idx + 1).trim();
      obj[k] = v === '' ? '*' : v;
    }
    return obj.org && obj.acct && obj.tenant && obj.seg && obj.owner ? obj : null;
  }

  function formatScopeKey(parts) {
    return `org=${parts.org}|acct=${parts.acct}|tenant=${parts.tenant}|seg=${parts.seg}|owner=${parts.owner}`;
  }

  function buildFallbackChain(scopeKey) {
    const parts = parseScopeKey(scopeKey);
    const chain = [];
    if (!parts) return chain;

    const steps = [
      ['owner', '*'],
      ['seg', '*'],
      ['tenant', '*'],
      ['acct', '*'],
      ['org', '*']
    ];

    let current = { ...parts };
    for (const [k, val] of steps) {
      current = { ...current, [k]: val };
      chain.push(formatScopeKey(current));
    }
    const globalKey = 'org=*|acct=*|tenant=*|seg=*|owner=*';
    if (chain[chain.length - 1] !== globalKey) chain.push(globalKey);
    return chain;
  }

  function findKeyCaseInsensitive(obj, target) {
    if (!obj || typeof obj !== 'object') return undefined;
    if (Object.prototype.hasOwnProperty.call(obj, target)) return obj[target];
    const lower = String(target).toLowerCase();
    if (Object.prototype.hasOwnProperty.call(obj, lower)) return obj[lower];
    for (const k of Object.keys(obj)) {
      if (k.toLowerCase() === lower) return obj[k];
    }
    return undefined;
  }

  function lookupAreaDomainAction(m, area, domain, action) {
    if (!m || typeof m !== 'object') return null;
    const aKey = String(area || '').trim();
    const dKey = String(domain || '').trim();
    const cKey = String(action || '').trim();
    const tries = [
      [aKey, dKey, cKey],
      [aKey, dKey, '*'],
      [aKey, '*', cKey],
      [aKey, '*', '*'],
      ['*', dKey, cKey],
      ['*', dKey, '*'],
      ['*', '*', cKey],
      ['*', '*', '*']
    ];
    for (const [a, d, c] of tries) {
      const D = findKeyCaseInsensitive(m, a);
      if (!D) continue;
      const A = findKeyCaseInsensitive(D, d);
      if (!A) continue;
      const out = findKeyCaseInsensitive(A, c);
      if (out) return out;
    }
    return null;
  }

  /**
   * Strict fail-closed evaluator returning `{ decision: 'ALLOW'|'DENY'|'ASK_SERVER', outcome, scope, reason? }`.
   */
  function decideStrict(snapshot, area, domain, action, dataDomain) {
    if (!snapshot || typeof snapshot !== 'object') {
      return { decision: 'ASK_SERVER', outcome: null, scope: null, reason: 'No access snapshot loaded.' };
    }
    if (!snapshot.enabled) {
      return { decision: 'ASK_SERVER', outcome: null, scope: null, reason: 'Snapshot is disabled for local evaluation.' };
    }
    if (snapshot.requiresServer) {
      return { decision: 'ASK_SERVER', outcome: null, scope: null, reason: 'Snapshot requires server evaluation.' };
    }
    const startKey = dataDomain
      ? scopeKeyFromDataDomain(dataDomain)
      : (snapshot.requestedScope ? String(snapshot.requestedScope).toLowerCase() : 'org=*|acct=*|tenant=*|seg=*|owner=*');

    const chain = dataDomain
      ? buildFallbackChain(startKey)
      : (Array.isArray(snapshot.requestedFallback)
          ? snapshot.requestedFallback.map(k => String(k).toLowerCase())
          : buildFallbackChain(startKey));

    const tryScopes = [startKey, ...chain];
    let sawScope = false;
    for (const key of tryScopes) {
      const scoped = findKeyCaseInsensitive(snapshot.scopes, key);
      if (!scoped) continue;
      sawScope = true;
      if (scoped.requiresServer) {
        return { decision: 'ASK_SERVER', outcome: null, scope: key, reason: `Scope ${key} requires server evaluation.` };
      }
      const out = lookupAreaDomainAction(scoped.matrix, area, domain, action);
      if (out) {
        return {
          decision: String(out.effect || 'DENY').toUpperCase() === 'ALLOW' ? 'ALLOW' : 'DENY',
          outcome: out,
          scope: key
        };
      }
    }
    if (!sawScope && dataDomain) {
      return { decision: 'ASK_SERVER', outcome: null, scope: startKey, reason: `No matching scope in snapshot for ${startKey}.` };
    }
    return { decision: 'DENY', outcome: null, scope: startKey };
  }

  /**
   * Returns all DataDomain scope keys in `snapshot.scopes` where `(area, domain, action)` is ALLOW.
   * Supports mixed-DataDomain page gating: "Does the user have access on at least 1 DataDomain?"
   */
  function matchingDataDomainScopes(snapshot, area, domain, action) {
    if (!snapshot || !snapshot.enabled || snapshot.requiresServer || !snapshot.scopes) return [];
    const matched = [];
    for (const [scopeKey, scoped] of Object.entries(snapshot.scopes)) {
      if (!scoped || scoped.requiresServer || !scoped.matrix) continue;
      const out = lookupAreaDomainAction(scoped.matrix, area, domain, action);
      if (out && String(out.effect || '').toUpperCase() === 'ALLOW') {
        matched.push(scopeKey);
      }
    }
    return matched;
  }

  /**
   * True if the principal is allowed `(area, domain, action)` on at least one DataDomain scope in the snapshot.
   */
  function canInAnyDataDomain(snapshot, area, domain, action) {
    if (decideStrict(snapshot, area, domain, action).decision === 'ALLOW') return true;
    return matchingDataDomainScopes(snapshot, area, domain, action).length > 0;
  }

  function decideOutcome(snapshot, dataDomain, area, domain, action) {
    const res = decideStrict(snapshot, area, domain, action, dataDomain);
    return res.outcome || null;
  }

  function decide(snapshot, dataDomain, area, domain, action) {
    const res = decideStrict(snapshot, area, domain, action, dataDomain);
    return res.decision === 'ALLOW' ? 'ALLOW' : 'DENY';
  }

  function can(snapshot, area, domain, action, dataDomain) {
    return decideStrict(snapshot, area, domain, action, dataDomain).decision === 'ALLOW';
  }

  function parseLeafExpr(expr) {
    if (typeof expr === 'string') {
      const parts = expr.trim().split('/');
      if (parts.length === 3 && parts[0] && parts[1] && parts[2]) {
        return { area: parts[0].trim(), functionalDomain: parts[1].trim(), action: parts[2].trim() };
      }
      return null;
    }
    if (expr && typeof expr === 'object' && expr.area && (expr.functionalDomain || expr.domain) && expr.action) {
      return {
        area: String(expr.area).trim(),
        functionalDomain: String(expr.functionalDomain || expr.domain).trim(),
        action: String(expr.action).trim()
      };
    }
    return null;
  }

  function formatLeaf(leaf) {
    return `${leaf.area}/${leaf.functionalDomain}/${leaf.action}`;
  }

  function evalLeaf(snapshot, leaf, dataDomain, anyDataDomain) {
    if (anyDataDomain && !dataDomain) {
      return canInAnyDataDomain(snapshot, leaf.area, leaf.functionalDomain, leaf.action);
    }
    return can(snapshot, leaf.area, leaf.functionalDomain, leaf.action, dataDomain);
  }

  /**
   * Evaluates a Quantum PermissionExpr against a snapshot (fail-closed).
   * Pass `options.anyDataDomain = true` to check whether the user has permission on at least 1 DataDomain.
   */
  function canExpr(snapshot, expr, dataDomain, options) {
    if (!expr) return false;
    const anyDomain = Boolean(options && options.anyDataDomain);
    if (typeof expr === 'object' && Array.isArray(expr.allOf) && expr.allOf.length > 0) {
      return expr.allOf.every(child => canExpr(snapshot, child, dataDomain, options));
    }
    if (typeof expr === 'object' && Array.isArray(expr.anyOf) && expr.anyOf.length > 0) {
      return expr.anyOf.some(child => canExpr(snapshot, child, dataDomain, options));
    }
    const leaf = parseLeafExpr(expr);
    if (!leaf) return false;
    return evalLeaf(snapshot, leaf, dataDomain, anyDomain);
  }

  function missingForExpr(snapshot, expr, dataDomain, options) {
    if (!expr || canExpr(snapshot, expr, dataDomain, options)) return [];
    const anyDomain = Boolean(options && options.anyDataDomain);
    const missing = new Set();
    function walk(node) {
      if (!node) return;
      if (typeof node === 'object' && Array.isArray(node.allOf) && node.allOf.length > 0) {
        for (const child of node.allOf) {
          if (!canExpr(snapshot, child, dataDomain, options)) walk(child);
        }
        return;
      }
      if (typeof node === 'object' && Array.isArray(node.anyOf) && node.anyOf.length > 0) {
        if (!canExpr(snapshot, node, dataDomain, options)) {
          for (const child of node.anyOf) walk(child);
        }
        return;
      }
      const leaf = parseLeafExpr(node);
      if (leaf && !evalLeaf(snapshot, leaf, dataDomain, anyDomain)) {
        missing.add(formatLeaf(leaf));
      }
    }
    walk(expr);
    return Array.from(missing);
  }

  function pageUseAnyDataDomain(pageSpec, dataDomain) {
    if (dataDomain) return false;
    const mode = pageSpec && pageSpec.dataDomainMode ? String(pageSpec.dataDomainMode).toUpperCase() : 'ANY_ACCESSIBLE_DOMAIN';
    return mode !== 'ACTIVE_DATA_DOMAIN';
  }

  function canEnterPage(snapshot, pageSpec, dataDomain) {
    if (!pageSpec || !pageSpec.entry) return false;
    return canExpr(snapshot, pageSpec.entry, dataDomain, { anyDataDomain: pageUseAnyDataDomain(pageSpec, dataDomain) });
  }

  function canAfford(snapshot, pageSpec, affordanceName, dataDomain) {
    if (!pageSpec || !pageSpec.affordances || !affordanceName) return false;
    const expr = pageSpec.affordances[affordanceName];
    if (!expr) return false;
    return canExpr(snapshot, expr, dataDomain, { anyDataDomain: pageUseAnyDataDomain(pageSpec, dataDomain) });
  }

  /**
   * Row-level action helper for mixed-DataDomain collections populated by Quantum's
   * `repo.fillUIActions(collection)`. Checks `row.actionList` (each item `{ action, disabled, ... }`).
   */
  function canRowAction(row, actionName) {
    if (!row || !actionName) return false;
    const list = Array.isArray(row.actionList) ? row.actionList : [];
    const target = String(actionName).trim().toLowerCase();
    return list.some(item => {
      if (!item) return false;
      if (typeof item === 'string') return item.trim().toLowerCase() === target;
      const act = String(item.action || item.label || '').trim().toLowerCase();
      return act === target && item.disabled !== true;
    });
  }

  /**
   * Returns all enabled UI action strings from a mixed-DataDomain collection row's `actionList`.
   */
  function enabledRowActions(row) {
    if (!row || !Array.isArray(row.actionList)) return [];
    const out = [];
    for (const item of row.actionList) {
      if (!item) continue;
      if (typeof item === 'string') {
        out.push(item);
      } else if (item.disabled !== true && (item.action || item.label)) {
        out.push(String(item.action || item.label));
      }
    }
    return out;
  }

  function resolvePageById(pagesIndex, pageId) {
    if (!pagesIndex || !pageId) return null;
    if (Array.isArray(pagesIndex)) {
      const target = String(pageId).trim().toLowerCase();
      return pagesIndex.find(p => p && p.id && String(p.id).trim().toLowerCase() === target) || null;
    }
    return findKeyCaseInsensitive(pagesIndex, pageId) || null;
  }

  /**
   * Filters navigation/menu items using `item.page`, `item.pageIntentionId` (resolved via
   * `options.pagesById`, failing closed if unresolved!), `item.entry`, or `item.requiredPermission`.
   */
  function filterNavItems(snapshot, items, dataDomain, options) {
    if (!Array.isArray(items)) return [];
    const requireExplicit = Boolean(options && options.requireExplicitPermission);
    const pagesIndex = options && options.pagesById;
    return items.filter(item => {
      if (!item || typeof item !== 'object') return false;
      if (item.page) {
        return canEnterPage(snapshot, item.page, dataDomain);
      }
      if (item.pageIntentionId) {
        const resolved = resolvePageById(pagesIndex, item.pageIntentionId);
        return resolved ? canEnterPage(snapshot, resolved, dataDomain) : false; // fail closed
      }
      const expr = item.entry || item.requiredPermission;
      if (!expr) return !requireExplicit;
      return canExpr(snapshot, expr, dataDomain, { anyDataDomain: !dataDomain });
    });
  }

  function explainPageAccess(snapshot, pageSpec, dataDomain) {
    if (!pageSpec) {
      return { pageId: null, route: null, accessible: false, missingEntryPermissions: [], affordances: {} };
    }
    const opts = { anyDataDomain: pageUseAnyDataDomain(pageSpec, dataDomain) };
    const accessible = canEnterPage(snapshot, pageSpec, dataDomain);
    const missingEntryPermissions = missingForExpr(snapshot, pageSpec.entry, dataDomain, opts);
    const rowAffordances = (pageSpec.rowAffordances && typeof pageSpec.rowAffordances === 'object') ? pageSpec.rowAffordances : {};
    const affordances = {};
    if (pageSpec.affordances && typeof pageSpec.affordances === 'object') {
      for (const [name, expr] of Object.entries(pageSpec.affordances)) {
        const allowed = canExpr(snapshot, expr, dataDomain, opts);
        affordances[name] = {
          allowed,
          rowBound: Boolean(rowAffordances[name]),
          rowAction: rowAffordances[name] || null,
          missingPermissions: allowed ? [] : missingForExpr(snapshot, expr, dataDomain, opts)
        };
      }
    }
    return {
      pageId: pageSpec.id || null,
      route: pageSpec.route || null,
      accessible,
      missingEntryPermissions,
      affordances
    };
  }

  /**
   * Wraps the JSON array returned by `POST /system/permissions/pages/evaluate` (authoritative
   * server path including DB policies, mixed-DataDomain scopes, and `excludedFields`).
   */
  function interpretPageEvaluateResponse(results) {
    const byId = Object.create(null);
    if (Array.isArray(results)) {
      for (const entry of results) {
        if (entry && entry.pageId) {
          byId[String(entry.pageId).trim().toLowerCase()] = entry;
        }
      }
    }
    function getPage(pageId) {
      return pageId ? (byId[String(pageId).trim().toLowerCase()] || null) : null;
    }
    function canEnter(pageId) {
      const p = getPage(pageId);
      return Boolean(p && p.accessible === true);
    }
    function canAffordOnPage(pageId, affordanceName) {
      const p = getPage(pageId);
      if (!p || !p.affordances || !affordanceName) return false;
      const aff = p.affordances[affordanceName];
      return Boolean(aff && aff.allowed === true);
    }
    function isFieldExcluded(pageId, fieldPath, domainKey) {
      const p = getPage(pageId);
      if (!p) return false;
      if (domainKey && p.excludedFieldsByDomain && typeof p.excludedFieldsByDomain === 'object') {
        const list = findKeyCaseInsensitive(p.excludedFieldsByDomain, domainKey);
        return Array.isArray(list) && list.includes(fieldPath);
      }
      return Array.isArray(p.excludedFields) && p.excludedFields.includes(fieldPath);
    }
    function filterNav(items, options) {
      if (!Array.isArray(items)) return [];
      const requireExplicit = Boolean(options && options.requireExplicitPermission);
      return items.filter(item => {
        if (!item || typeof item !== 'object') return false;
        const pid = item.pageIntentionId || (item.page && item.page.id);
        if (!pid) return !requireExplicit;
        return canEnter(pid);
      });
    }
    return {
      getPage,
      canEnterPage: canEnter,
      canAfford: canAffordOnPage,
      isFieldExcluded,
      filterNavItems: filterNav
    };
  }

  return {
    scopeKeyFromDataDomain,
    buildFallbackChain,
    lookupAreaDomainAction,
    decide,
    decideOutcome,
    decideStrict,
    can,
    canInAnyDataDomain,
    matchingDataDomainScopes,
    canExpr,
    missingForExpr,
    canEnterPage,
    canAfford,
    canRowAction,
    enabledRowActions,
    filterNavItems,
    explainPageAccess,
    interpretPageEvaluateResponse,
    interpretCheckResponse: function (check) {
      if (!check) return { decision: 'DENY', scope: 'DEFAULT', constraints: [] };
      const decision = (check.decision || (check.finalEffect ? String(check.finalEffect).toUpperCase() : 'DENY'));
      const scope = (check.decisionScope || 'DEFAULT');
      const constraints = Array.isArray(check.scopedConstraints) ? check.scopedConstraints : [];
      return {
        decision,
        scope,
        constraints,
        filterConstraintsPresent: !!check.filterConstraintsPresent,
        filterConstraints: Array.isArray(check.filterConstraints) ? check.filterConstraints : []
      };
    },
    interpretEvaluateResponse: function (res) {
      if (!res) return { allow: {}, deny: {}, decisions: {}, evalModeUsed: 'LEGACY' };
      const allow = res.allow || {};
      const deny = res.deny || {};
      const decisions = res.decisions || {};
      const evalModeUsed = res.evalModeUsed || 'LEGACY';
      function getDecision(area, domain, action) {
        const dom = findKeyCaseInsensitive(decisions, area);
        if (!dom) return null;
        const actMap = findKeyCaseInsensitive(dom, domain);
        if (!actMap) return null;
        return findKeyCaseInsensitive(actMap, action) || null;
      }
      return { allow, deny, decisions, evalModeUsed, getDecision };
    }
  };
}));
