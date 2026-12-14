package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.time.Duration;
import java.util.*;
import java.util.function.Function;

/** A short-lived picker snapshot. Uploads always perform their own live inventory check. */
final class WarehouseProductCatalog {
  private static final int BATCH_SIZE = 100;
  private static final long TTL = Duration.ofMinutes(1).toNanos();
  private final ObjectMapper mapper;
  private final String environment;
  private final Function<Map<String, Object>, JsonNode> inventory;
  private final LinkedHashMap<Long, Entry> cache = new LinkedHashMap<>(16, .75f, true);

  private static final class Entry {
    List<String> skus;
    ArrayNode snapshot;
    long loadedAt;
  }

  WarehouseProductCatalog(ObjectMapper mapper, String environment, Function<Map<String, Object>, JsonNode> inventory) {
    this.mapper = mapper;
    this.environment = environment;
    this.inventory = inventory;
  }

  ArrayNode read(long warehouseId, JsonNode products) {
    require(products.isArray(), "商品目录暂时不可用，请重新加载");
    var eligible = new TreeSet<String>();
    for (var product : products) {
      if (!"jushuitan".equals(product.path("source").asText())
          || !environment.equals(product.path("jstEnvironment").asText())
          || !product.path("enabled").asBoolean() || product.path("historicalOnly").asBoolean()) continue;
      String sku = product.path("jstSku").asText("").trim();
      if (!sku.isEmpty() && sku.length() <= 40 && !sku.contains(",")) eligible.add(sku);
    }
    var skus = List.copyOf(eligible);
    Entry entry;
    synchronized (cache) {
      entry = cache.computeIfAbsent(warehouseId, key -> new Entry());
      if (cache.size() > 16) cache.pollFirstEntry();
    }
    // Coalesce concurrent reads of one warehouse without holding the service's order lock.
    synchronized (entry) {
      if (entry.snapshot != null && System.nanoTime() - entry.loadedAt < TTL && skus.equals(entry.skus))
        return entry.snapshot;
      var items = mapper.createArrayNode();
      for (int start = 0; start < skus.size(); start += BATCH_SIZE)
        readBatch(warehouseId, skus.subList(start, Math.min(start + BATCH_SIZE, skus.size())), items);
      entry.skus = skus;
      entry.snapshot = items;
      entry.loadedAt = System.nanoTime();
      return items;
    }
  }

  private void readBatch(long warehouseId, List<String> batch, ArrayNode items) {
    var remaining = new HashSet<>(batch);
    String skuIds = String.join(",", batch);
    for (int page = 1; ; page++) {
      var data = inventory.apply(Map.of("wms_co_id", warehouseId, "sku_ids", skuIds,
          "has_lock_qty", true, "page_index", page, "page_size", BATCH_SIZE));
      var rows = data.path("inventorys");
      require(rows.isArray() && data.path("has_next").isBoolean()
          && (!data.has("page_index") || data.path("page_index").asInt() == page), "仓库商品分页异常，请重新加载");
      for (var row : rows) {
        String sku = row.path("sku_id").asText("");
        require(Long.toString(warehouseId).equals(row.path("wms_co_id").asText())
            && remaining.remove(sku) && row.path("qty").isNumber(), "仓库库存记录与查询不符，请重新加载");
        // A zero balance is still a stock record, consistent with SKU validation at upload.
        items.addObject().put("skuId", sku).set("qty", row.get("qty"));
      }
      if (!data.path("has_next").booleanValue()) {
        require(!data.has("data_count") || data.path("data_count").asInt(-1) == batch.size() - remaining.size(),
            "仓库商品记录不完整，请重新加载");
        return;
      }
      require(!rows.isEmpty() && !remaining.isEmpty(), "仓库商品分页未完成，请重新加载");
    }
  }
}
