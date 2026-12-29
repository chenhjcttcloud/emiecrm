export function addOrderProducts(items, products, selected) {
  const next = items.filter(item => item.product || item.qty !== '' || item.price !== '').map(item => ({...item}));
  const added = new Set(next.map(item => item.product));
  const byId = new Map(products.map(product => [product.id, product]));
  for (const id of selected) {
    const product = byId.get(id);
    if (!product || added.has(id)) continue;
    next.push({product: id, qty: '', price: product.price ?? ''});
    added.add(id);
  }
  return next;
}
