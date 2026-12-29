// Shop IDs are decimal strings. Number conversion would lose precision for ERP IDs above 2^53.
export function shopEntry(id, name) {
  if (typeof id === 'number' && !Number.isSafeInteger(id)) throw Error('店铺编号精度有误，请手动填写完整编号');
  id = String(id ?? '').trim();
  name = String(name ?? '').trim();
  if (!/^(0|[1-9]\d{0,18})$/.test(id) || BigInt(id) > 9223372036854775807n)
    throw Error('请输入有效店铺编号，线下店铺请填 0');
  if (!name || name.length > 191 || /[\u0000-\u001f\u007f-\u009f]/.test(name))
    throw Error('请填写店铺名称，最多 191 个字');
  return {id, name};
}

export function readOrderScope(data) {
  if (!Number.isSafeInteger(data?.revision) || typeof data.enabled !== 'boolean'
      || !['production','sandbox'].includes(data.environment) || !Array.isArray(data.departments)
      || !Array.isArray(data.members) || data.departments.some(row => !row.departmentId || !Array.isArray(row.shops))
      || data.members.some(row => !row.name || !Array.isArray(row.shopIds)
        || !['company','department','selected','none'].includes(row.mode))) {
    throw Error('无法读取订单权限，请刷新后重试');
  }
  return data;
}

export function departmentDraft(scope, departmentId, users) {
  const shops = scope.departments.find(row => row.departmentId === departmentId)?.shops ?? [];
  const members = users.filter(user => (user.departmentId || '') === departmentId).map(user => {
    const grant = scope.members.find(row => row.name === user.name && row.departmentId === departmentId);
    const mode = user.role === '管理员' ? 'company' : grant?.mode || 'none';
    return {user, mode, shopIds: mode === 'selected' ? grant.shopIds : []};
  });
  return {departmentId, shops, members};
}

export function changeShops(draft, shops) {
  const ids = new Set(shops.map(item => item.id));
  const members = draft.members.map(member => {
    if (member.mode !== 'selected') return member;
    const shopIds = member.shopIds.filter(id => ids.has(id));
    return {...member, mode:shopIds.length ? 'selected' : 'none', shopIds};
  });
  return {...draft, shops, members};
}

// The API saves a single, versioned configuration. Only replace the edited department.
export function scopeWithDraft(scope, {departmentId,shops,members}) {
  const departments = scope.departments.filter(row => row.departmentId !== departmentId);
  const remaining = scope.members.filter(row => row.departmentId !== departmentId);
  const ids = new Set(shops.map(shop => shop.id));
  if (ids.size !== shops.length || departments.some(row => row.shops.some(shop => ids.has(shop.id))))
    throw Error('同一家店铺只能分配给一个部门');
  if (departmentId && shops.length) departments.push({departmentId,shops});
  for (const {user,mode,shopIds} of members) {
    if (user.role === '管理员' || mode === 'none') continue;
    if (!departmentId && mode !== 'company') throw Error('未分配部门的成员只能单独授权全公司');
    if (mode === 'selected' && (!shopIds.length || shopIds.some(id => !ids.has(id))))
      throw Error('请为 ' + user.displayName + ' 选择本部门的店铺，或将权限改为无权限');
    remaining.push({departmentId,name:user.name,mode,shopIds:mode === 'selected' ? shopIds : []});
  }
  const {revision,enabled,environment} = scope;
  return {revision,enabled,environment,departments,members:remaining};
}
