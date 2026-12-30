import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const ACLClient = require('../../main/resources/META-INF/resources/security/acl-client.js');

const snapshot = {
  enabled: true,
  requiresServer: false,
  requestedScope: 'org=acme|acct=a1|tenant=t1|seg=0|owner=alice@acme.com',
  requestedFallback: [
    'org=acme|acct=a1|tenant=t1|seg=0|owner=*',
    'org=*|acct=*|tenant=*|seg=*|owner=*'
  ],
  scopes: {
    'org=acme|acct=a1|tenant=t1|seg=0|owner=alice@acme.com': {
      requiresServer: false,
      matrix: {
        sales: {
          order: {
            list: { effect: 'ALLOW', rule: 'order-reviewer-list', priority: 10, finalRule: true },
            view: { effect: 'ALLOW', rule: 'order-reviewer-view', priority: 10, finalRule: true },
            approve: { effect: 'ALLOW', rule: 'order-reviewer-approve', priority: 10, finalRule: true }
          },
          customer: {
            view: { effect: 'ALLOW', rule: 'customer-view', priority: 10, finalRule: true }
          }
        },
        ui: {
          diagnostics: {
            open: { effect: 'ALLOW', rule: 'ui-diag', priority: 10, finalRule: true }
          }
        }
      }
    }
  }
};

const ordersReviewPage = {
  id: 'orders.review',
  route: '/orders/review',
  entry: {
    allOf: [
      { area: 'SALES', functionalDomain: 'ORDER', action: 'LIST' },
      { area: 'sales', functionalDomain: 'customer', action: 'VIEW' }
    ]
  },
  affordances: {
    approveOrder: 'sales/order/APPROVE',
    deleteOrder: 'sales/order/DELETE',
    diagnosticsDrawer: 'ui/diagnostics/open'
  }
};

const executiveHubPage = {
  id: 'executive.hub',
  route: '/hub',
  entry: {
    anyOf: [
      'billing/invoice/LIST',
      'sales/order/LIST'
    ]
  }
};

const adminSettingsPage = {
  id: 'admin.settings',
  route: '/admin/settings',
  entry: 'system/settings/UPDATE'
};

test('case-insensitive lookup and strict fail-closed semantics', () => {
  assert.equal(ACLClient.can(snapshot, 'SALES', 'ORDER', 'APPROVE'), true);
  assert.equal(ACLClient.can(snapshot, 'sales', 'order', 'delete'), false);

  const missingSnap = ACLClient.decideStrict(null, 'sales', 'order', 'list');
  assert.equal(missingSnap.decision, 'ASK_SERVER');

  const requiresServerSnap = { ...snapshot, requiresServer: true };
  assert.equal(ACLClient.decideStrict(requiresServerSnap, 'sales', 'order', 'list').decision, 'ASK_SERVER');
  assert.equal(ACLClient.can(requiresServerSnap, 'sales', 'order', 'list'), false);
});

test('PageIntention evaluation: allOf, anyOf, affordances, and explainPageAccess', () => {
  assert.equal(ACLClient.canEnterPage(snapshot, ordersReviewPage), true);
  assert.equal(ACLClient.canAfford(snapshot, ordersReviewPage, 'approveOrder'), true);
  assert.equal(ACLClient.canAfford(snapshot, ordersReviewPage, 'deleteOrder'), false);
  assert.equal(ACLClient.canAfford(snapshot, ordersReviewPage, 'diagnosticsDrawer'), true);

  assert.equal(ACLClient.canEnterPage(snapshot, executiveHubPage), true);
  assert.equal(ACLClient.canEnterPage(snapshot, adminSettingsPage), false);

  const explained = ACLClient.explainPageAccess(snapshot, ordersReviewPage);
  assert.equal(explained.accessible, true);
  assert.deepEqual(explained.missingEntryPermissions, []);
  assert.equal(explained.affordances.approveOrder.allowed, true);
  assert.equal(explained.affordances.deleteOrder.allowed, false);
  assert.deepEqual(explained.affordances.deleteOrder.missingPermissions, ['sales/order/DELETE']);

  const deniedExplained = ACLClient.explainPageAccess(snapshot, adminSettingsPage);
  assert.equal(deniedExplained.accessible, false);
  assert.deepEqual(deniedExplained.missingEntryPermissions, ['system/settings/UPDATE']);
});

test('filterNavItems gates sidebar navigation strictly by PageIntention without hardcoded roles', () => {
  const nav = [
    { label: 'Home', to: '/' },
    { label: 'Order Review', to: '/orders/review', page: ordersReviewPage },
    { label: 'Executive Hub', to: '/hub', page: executiveHubPage },
    { label: 'Admin Settings', to: '/admin/settings', page: adminSettingsPage }
  ];

  const visible = ACLClient.filterNavItems(snapshot, nav);
  assert.deepEqual(visible.map(i => i.label), ['Home', 'Order Review', 'Executive Hub']);

  const strictVisible = ACLClient.filterNavItems(snapshot, nav, undefined, { requireExplicitPermission: true });
  assert.deepEqual(strictVisible.map(i => i.label), ['Order Review', 'Executive Hub']);

  // pageIntentionId must fail closed when unresolved, and resolve cleanly when pagesById is provided
  const idNav = [
    { label: 'By Id Known', pageIntentionId: 'orders.review' },
    { label: 'By Id Unknown', pageIntentionId: 'missing.page' }
  ];
  assert.deepEqual(ACLClient.filterNavItems(snapshot, idNav).map(i => i.label), []);
  assert.deepEqual(
    ACLClient.filterNavItems(snapshot, idNav, undefined, { pagesById: [ordersReviewPage] }).map(i => i.label),
    ['By Id Known']
  );
});

test('mixed-DataDomain page entry (at least 1 DataDomain) and per-row actionList helpers', () => {
  const mixedSnapshot = {
    enabled: true,
    requiresServer: false,
    requestedScope: 'org=acme|acct=a1|tenant=t1|seg=0|owner=alice@acme.com',
    scopes: {
      'org=acme|acct=a1|tenant=t1|seg=0|owner=alice@acme.com': {
        requiresServer: false,
        matrix: {} // denied in user's own default DataDomain
      },
      'org=partner-shared|acct=*|tenant=*|seg=*|owner=*': {
        requiresServer: false,
        matrix: {
          catalog: { item: { list: { effect: 'ALLOW', rule: 'shared-catalog-list' } } }
        }
      }
    }
  };

  const anyDomainPage = {
    id: 'catalog.shared',
    route: '/catalog',
    dataDomainMode: 'ANY_ACCESSIBLE_DOMAIN',
    entry: 'catalog/item/LIST'
  };
  const activeDomainPage = {
    id: 'catalog.create',
    route: '/catalog/new',
    dataDomainMode: 'ACTIVE_DATA_DOMAIN',
    entry: 'catalog/item/LIST'
  };

  assert.equal(ACLClient.canInAnyDataDomain(mixedSnapshot, 'catalog', 'item', 'LIST'), true);
  assert.deepEqual(
    ACLClient.matchingDataDomainScopes(mixedSnapshot, 'catalog', 'item', 'LIST'),
    ['org=partner-shared|acct=*|tenant=*|seg=*|owner=*']
  );
  assert.equal(ACLClient.canEnterPage(mixedSnapshot, anyDomainPage), true);
  assert.equal(ACLClient.canEnterPage(mixedSnapshot, activeDomainPage), false);

  // Per-row UIActionList populated by repo.fillUIActions(collection) for mixed-DataDomain rows
  const ownRow = { id: '1', actionList: [{ action: 'VIEW' }, { action: 'UPDATE' }, { action: 'DELETE', disabled: true }] };
  const sharedRow = { id: '2', actionList: [{ action: 'VIEW' }] };

  assert.equal(ACLClient.canRowAction(ownRow, 'UPDATE'), true);
  assert.equal(ACLClient.canRowAction(ownRow, 'DELETE'), false);
  assert.equal(ACLClient.canRowAction(sharedRow, 'UPDATE'), false);
  assert.deepEqual(ACLClient.enabledRowActions(ownRow), ['VIEW', 'UPDATE']);

  // Server /system/permissions/pages/evaluate response interpreter
  const pageEval = ACLClient.interpretPageEvaluateResponse([
    {
      pageId: 'invoices.approval',
      accessible: true,
      affordances: { approveInvoice: { allowed: true }, deleteInvoice: { allowed: false } },
      excludedFields: ['costCenterSecret'],
      excludedFieldsByDomain: { 'billing/invoice': ['costCenterSecret'] }
    }
  ]);
  assert.equal(pageEval.canEnterPage('invoices.approval'), true);
  assert.equal(pageEval.canAfford('invoices.approval', 'approveInvoice'), true);
  assert.equal(pageEval.canAfford('invoices.approval', 'deleteInvoice'), false);
  assert.equal(pageEval.isFieldExcluded('invoices.approval', 'costCenterSecret', 'billing/invoice'), true);
  assert.equal(pageEval.isFieldExcluded('invoices.approval', 'costCenterSecret', 'billing/vendor'), false);
});
