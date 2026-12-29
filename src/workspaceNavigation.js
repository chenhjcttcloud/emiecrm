export const workspacePages = {
  retail:'retail.read',
  'dashboard-sales':'dashboard.read',
  'targets-company':'dashboard.targets.manage',
  'sales-orders':'business.read', 'order-items':'business.read',
  'targets-personnel':'business.read',
  advance:'business.read', 'receipt-orders':'business.read',
  customers:'business.read', products:'business.read',
  'legacy-history':'business.read',
  'sys-users':'system.manage', 'sys-roles':'system.manage',
  'sys-departments':'system.manage', 'sys-audit':'system.manage',
  'sys-payment-methods':'system.manage', 'sys-backup':'system.manage',
};

function canOpen(page,permissions){
  return (page==='order-items' && permissions.includes('order.items.read')) ||
    (page==='receipt-orders' && permissions.includes('payment.read')) ||
    (page==='sales-orders' && permissions.includes('order.read')) ||
    (Object.hasOwn(workspacePages,page) && permissions.includes(workspacePages[page]));
}

export function defaultWorkspacePage(permissions){
  return ['sales-orders','order-items','receipt-orders','dashboard-sales','targets-company','retail','sys-users']
    .find(page=>canOpen(page,permissions)) || 'dashboard-sales';
}

export function resolveWorkspacePage(page,permissions){
  page=canonicalWorkspacePage(page);
  // Everyone can open the monthly summary. Keep the existing landing page for other roles.
  return page==='dashboard-sales'||canOpen(page,permissions)
    ? page : defaultWorkspacePage(permissions);
}

export function canonicalWorkspacePage(page){
  if(page==='sales-items')return 'order-items';
  if(page==='dashboard-targets')return 'targets-company';
  if(page==='sales-targets')return 'targets-personnel';
  return page==='orders'?'sales-orders':['receipts','sales-receipts'].includes(page)?'receipt-orders':page;
}
