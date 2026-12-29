package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.emie.crm.repository.CrmRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** One read per tick. The shop row serializes claims and the commit of a page with its checkpoint. */
@Service
public class RetailSyncService {
  private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
  private static final DateTimeFormatter FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  private static final long INTERVAL = Duration.ofMinutes(15).toMillis();
  private static final long LEASE = Duration.ofMinutes(2).toMillis();
  private static final int PAGE_SIZE = 50;
  private static final int BUYER_ACCOUNT_BACKFILL_VERSION = 2;
  private static final String SHOP = """
      SELECT shop_id, site, revision, sync_payload, next_sync FROM retail_shops
      WHERE environment=? AND enabled=1
      """;
  private final CrmRepository db;
  private final JushuitanClient client;
  private final RetailOrderMapper mapper;
  private final String environment;
  private final TransactionTemplate tx;
  private Clock clock = Clock.systemUTC();
  private ScheduledExecutorService worker;

  public RetailSyncService(CrmRepository db, JushuitanClient client, RetailOrderMapper mapper,
      PlatformTransactionManager manager, @Value("${CRM_JST_ENV:sandbox}") String environment) {
    this.db = db;
    this.client = client;
    this.mapper = mapper;
    this.tx = new TransactionTemplate(manager);
    this.environment = environment;
  }

  @PostConstruct void start() {
    worker = Executors.newSingleThreadScheduledExecutor(task -> {
      var thread = new Thread(task, "crm-retail-sync");
      thread.setDaemon(true);
      return thread;
    });
    worker.scheduleWithFixedDelay(() -> {
      try {
        tick();
      } catch (RuntimeException error) {
        // A failed DB transaction leaves the last committed cursor recoverable. Never log order data.
        LoggerFactory.getLogger(RetailSyncService.class).warn("零售订单同步调度失败，稍后重试 ({})", error.getClass().getSimpleName());
      }
    }, 10, 1, TimeUnit.SECONDS);
  }

  @PreDestroy void stop() {
    if (worker != null) worker.shutdownNow();
  }

  public ObjectNode status(JsonNode payload) {
    var job = payload == null ? db.object() : payload;
    return db.object().put("status", job.path("status").asText("IDLE"))
        .put("lastSuccessAt", job.path("lastSuccessAt").asText(""))
        .put("error", job.path("error").asText("")).put("processed", job.path("processed").asLong())
        .put("from", job.path("from").asText("")).put("until", job.path("until").asText(""));
  }

  private record Shop(String id, String site, long revision, ObjectNode job, long due) {}
  private Shop load(String suffix, Object parameter) {
    var rows = db.rows(SHOP + suffix, environment, parameter);
    if (rows.isEmpty()) return null;
    var row = rows.getFirst();
    ObjectNode job = row.get("sync_payload") == null ? db.object() : (ObjectNode) db.parse(row.get("sync_payload").toString());
    return new Shop(row.get("shop_id").toString(), row.get("site").toString(),
        ((Number) row.get("revision")).longValue(), job, ((Number) row.get("next_sync")).longValue());
  }

  private void save(Shop shop, long due) {
    db.jdbc().update("UPDATE retail_shops SET sync_payload=?,next_sync=? WHERE environment=? AND shop_id=?",
        db.encode(shop.job()), due, environment, shop.id());
  }

  /** A manual request queues work or retries the failed page without stealing a live lease. */
  public void request(String shopId) {
    require(client.configured(), "尚未配置聚水潭连接");
    tx.executeWithoutResult(transaction -> {
      var shop = load("AND shop_id=? FOR UPDATE", shopId);
      require(shop != null, "请先启用零售店铺");
      var job = shop.job();
      if (shop.revision() == job.path("revision").asLong() && "RUNNING".equals(job.path("status").asText())
          && job.has("claim") && shop.due() > clock.millis()) return;
      prepare(shop);
      job.remove("claim");
      save(shop, 0);
    });
  }

  private void prepare(Shop shop) {
    var job = shop.job();
    String previousSource = job.path("acceptedSource").asText("");
    if (!prepare(job, shop.revision(), clock)) return;
    String source = RetailOrderMapper.acceptedSource(shop.site());
    job.put("acceptedSource", source);

    if (job.path("buyerAccountBackfilled").asInt() < BUYER_ACCOUNT_BACKFILL_VERSION) {
      String earliest = db.jdbc().queryForObject("""
          SELECT MIN(modified_at) FROM retail_orders WHERE environment=? AND shop_id=?
            AND JSON_CONTAINS_PATH(payload,'one','$.buyerAccount')=0
          """, String.class, environment, shop.id());
      if (earliest != null && earliest.compareTo(job.path("from").asText()) < 0)
        job.put("from", earliest).put("cursor", earliest);
      job.put("buyerAccountBackfill", true);
    }
    if (source.isEmpty() || source.equals(previousSource) || !job.hasNonNull("watermark")) return;

    // A newly verified source can have older review rows. Re-read original orders so that
    // split/merge and other fields deliberately absent from the stored summary are checked again.
    String earliest = db.jdbc().queryForObject("""
        SELECT MIN(modified_at) FROM retail_orders WHERE environment=? AND shop_id=?
          AND payload->>'$.classification'='REVIEW' AND payload->>'$.source'=? AND payload->>'$.reason'=?
        """, String.class, environment, shop.id(), source, RetailOrderMapper.UNVERIFIED_SOURCE);
    if (earliest != null && earliest.compareTo(job.path("from").asText()) < 0)
      job.put("from", earliest).put("cursor", earliest);
  }

  static boolean prepare(ObjectNode job, long revision, Clock clock) {
    boolean newCycle = job.path("revision").asLong(-1) != revision ||
        !Set.of("FAILED", "RUNNING").contains(job.path("status").asText());
    if (newCycle) {
      var now = LocalDateTime.ofInstant(clock.instant(), SHANGHAI).withNano(0);
      var begin = now.toLocalDate().minusDays(29).atStartOfDay();
      if (job.hasNonNull("watermark")) {
        var previous = LocalDateTime.parse(job.path("watermark").asText(), FORMAT);
        require(!previous.isAfter(now), "服务器时间早于上次零售同步时间");
        begin = previous.minusMinutes(15);
        // Once across midnight, replay yesterday as well as today's late updates.
        var yesterday = now.toLocalDate().minusDays(1).atStartOfDay();
        if (previous.toLocalDate().isBefore(now.toLocalDate()) && begin.isAfter(yesterday)) begin = yesterday;
      }
      job.retain("watermark", "lastSuccessAt", "buyerAccountBackfilled");
      job.put("revision", revision).put("from", FORMAT.format(begin)).put("until", FORMAT.format(now))
          .put("cursor", FORMAT.format(begin)).put("archive", false).put("page", 1).put("processed", 0);
    }
    job.put("status", "RUNNING").remove("error");
    return newCycle;
  }

  static Map<String, Object> parameters(String id, JsonNode job) {
    var cursor = LocalDateTime.parse(job.path("cursor").asText(), FORMAT);
    var cutoff = LocalDateTime.parse(job.path("until").asText(), FORMAT);
    var windowEnd = cursor.toLocalDate().plusDays(7).atStartOfDay().minusSeconds(1);
    var params = new HashMap<String, Object>();
    params.put("shop_id", Long.parseLong(id));
    if ("0".equals(id)) params.put("is_offline_shop", true);
    params.put("modified_begin", FORMAT.format(cursor));
    params.put("modified_end", FORMAT.format(windowEnd.isBefore(cutoff) ? windowEnd : cutoff));
    params.put("page_index", job.path("page").asInt());
    params.put("page_size", PAGE_SIZE);
    params.put("archive", job.path("archive").asBoolean());
    return params;
  }

  private Shop claim() {
    return tx.execute(transaction -> {
      // Queue existing completed shops for their first buyer-account backfill without
      // stealing a running lease or waiting for the next scheduled incremental cycle.
      var shop = load("""
          AND (next_sync<=? OR (sync_payload->>'$.status'='COMPLETE'
            AND COALESCE(sync_payload->>'$.buyerAccountBackfilled','0')<>'%d'
            AND EXISTS(SELECT 1 FROM retail_orders r WHERE r.environment=retail_shops.environment
              AND r.shop_id=retail_shops.shop_id AND JSON_CONTAINS_PATH(r.payload,'one','$.buyerAccount')=0)))
          ORDER BY next_sync,shop_id LIMIT 1 FOR UPDATE SKIP LOCKED
          """.formatted(BUYER_ACCOUNT_BACKFILL_VERSION), clock.millis());
      if (shop == null) return null;
      prepare(shop);
      shop.job().put("claim", UUID.randomUUID().toString());
      save(shop, clock.millis() + LEASE);
      return shop;
    });
  }

  private Shop lockedClaim(Shop claimed) {
    var shop = load("AND shop_id=? FOR UPDATE", claimed.id());
    return shop != null && shop.revision() == claimed.revision() && shop.due() > clock.millis()
        && shop.job().path("claim").equals(claimed.job().path("claim")) ? shop : null;
  }

  void tick() {
    if (!client.configured() || Thread.currentThread().isInterrupted()) return;
    var claimed = claim();
    if (claimed == null) return;
    try {
      var params = parameters(claimed.id(), claimed.job());
      // No transaction spans the gateway request. Only normalized summaries enter MySQL.
      var response = client.query(JushuitanDocumentService.SALES, params);
      var rows = validatedPage(response, claimed.job());
      var summaries = new ArrayList<Object[]>();
      for (var row : rows) {
        require(claimed.id().equals(JushuitanDocumentService.shopIdentifier(row.path("shop_id"))), "订单店铺不符");
        var order = mapper.map(row, environment, claimed.id(), claimed.site());
        var modified = order.path("modified").asText();
        require(modified.compareTo(params.get("modified_begin").toString()) >= 0
            && modified.compareTo(params.get("modified_end").toString()) <= 0, "订单更新时间超出查询范围");
        summaries.add(new Object[]{environment, claimed.id(), order.path("oId").asText(), order.path("soId").asText(),
            order.path("orderDate").asText().substring(0, 10), modified, order.path("ts").asLong(), db.encode(order)});
      }
      tx.executeWithoutResult(transaction -> {
        var shop = lockedClaim(claimed);
        if (shop == null) return;
        if (!summaries.isEmpty()) {
          db.jdbc().batchUpdate(UPSERT, summaries);
          if (RetailReportService.FLAGSHIP_SHOP_ID.equals(shop.id())) db.publish(new SalesTargetUpdates.Changed());
        }
        advance(shop.job(), response.path("data"), params.get("modified_end").toString(), rows.size(), clock);
        shop.job().remove("claim");
        save(shop, clock.millis() + ("COMPLETE".equals(shop.job().path("status").asText()) ? INTERVAL : 0));
      });
    } catch (RuntimeException error) {
      tx.executeWithoutResult(transaction -> {
        var shop = lockedClaim(claimed);
        if (shop == null) return;
        var job = shop.job();
        job.remove("claim");
        if (error instanceof ChangedPage) {
          // Discard only this group's progress. Re-reading committed rows is safe via the versioned upsert.
          job.put("processed", job.path("processed").asLong() - job.path("pageRows").asLong());
          resetPaging(job);
        }
        job.put("status", "FAILED").put("error", error instanceof ChangedPage
            ? "分页期间订单重复或数量变化，将自动重查当前时段" : "订单同步未完成，已保留进度，可重试");
        save(shop, clock.millis() + INTERVAL);
      });
    }
  }

  private static class ChangedPage extends RuntimeException {}

  static JsonNode validatedPage(JsonNode response, JsonNode job) {
    require("0".equals(response.path("code").asText()), "聚水潭订单查询失败");
    var data = response.path("data");
    int page = job.path("page").asInt();
    // A shrinking result can even make a previously valid last page disappear.
    if (job.has("total") && data.has("data_count") && data.path("data_count").asLong(-1) != job.path("total").asLong())
      throw new ChangedPage();
    require(!data.has("page_index") || data.path("page_index").asInt(-1) == page, "订单页码不符");
    require(data.path("has_next").isBoolean(), "订单分页标志无效");
    var rows = data.path("orders");
    var more = data.path("has_next").asBoolean();
    if (page > 1 && !more && (rows.isNull() || rows.isArray() && rows.isEmpty())) throw new ChangedPage();
    if (page == 1 && rows.isNull() && !more && data.path("data_count").asLong(-1) == 0) {
      rows = JsonNodeFactory.instance.arrayNode();
    }
    require(rows.isArray() && rows.size() <= PAGE_SIZE && (!more || !rows.isEmpty() && page < 10000),
        "订单分页结果无效");
    long count = job.path("pageRows").asLong() + rows.size();
    if (data.has("data_count") || job.has("total")) {
      long total = data.path("data_count").asLong(-1);
      if (total < 0 || (more ? count >= total : count != total)) {
        throw new ChangedPage();
      }
    }
    // The overall count can stay constant while an order moves across a page boundary.
    var seen = new HashSet<String>();
    for (var id : job.path("previousIds")) seen.add(id.asText());
    for (var row : rows) {
      String id = JushuitanDocumentService.identifier(row.path("o_id"));
      require(!id.isEmpty(), "订单内部单号无效");
      if (!seen.add(id)) throw new ChangedPage();
    }
    return rows;
  }

  private static void resetPaging(ObjectNode job) {
    job.remove(List.of("total", "pageRows", "previousIds"));
    job.put("page", 1);
  }

  static void advance(ObjectNode job, JsonNode data, String end, int size, Clock clock) {
    job.put("processed", job.path("processed").asLong() + size);
    if (data.path("has_next").asBoolean()) {
      if (data.has("data_count")) job.put("total", data.path("data_count").asLong());
      var previousIds = job.putArray("previousIds");
      for (var row : data.path("orders")) previousIds.add(JushuitanDocumentService.identifier(row.path("o_id")));
      job.put("pageRows", job.path("pageRows").asLong() + size).put("page", job.path("page").asInt() + 1);
      return;
    }
    resetPaging(job);
    if (!job.path("archive").asBoolean()) {
      job.put("archive", true);
    } else if (!end.equals(job.path("until").asText())) {
      job.put("archive", false).put("cursor", FORMAT.format(LocalDateTime.parse(end, FORMAT).plusSeconds(1)));
    } else {
      job.put("status", "COMPLETE").put("watermark", end).put("lastSuccessAt", clock.instant().toString());
      if (job.path("buyerAccountBackfill").asBoolean()) {
        job.put("buyerAccountBackfilled", BUYER_ACCOUNT_BACKFILL_VERSION);
        job.remove("buyerAccountBackfill");
      }
    }
  }

  // Assign the version fields last so every guarded update compares with the original version.
  // Equal versions can revalidate the source. An older original with the same stable buyer
  // can supply a missing account while preserving the stored order version and amount.
  private static final String UPSERT = """
      INSERT INTO retail_orders(environment,shop_id,o_id,so_id,order_date,modified_at,modified_ts,payload)
      VALUES(?,?,?,?,?,?,?,?) AS incoming
      ON DUPLICATE KEY UPDATE
        so_id=IF((incoming.modified_at,incoming.modified_ts)>(retail_orders.modified_at,retail_orders.modified_ts),incoming.so_id,retail_orders.so_id),
        order_date=IF((incoming.modified_at,incoming.modified_ts)>(retail_orders.modified_at,retail_orders.modified_ts),incoming.order_date,retail_orders.order_date),
        payload=IF((incoming.modified_at,incoming.modified_ts)>(retail_orders.modified_at,retail_orders.modified_ts)
          OR ((incoming.modified_at,incoming.modified_ts)=(retail_orders.modified_at,retail_orders.modified_ts)
              AND incoming.so_id=retail_orders.so_id AND incoming.order_date=retail_orders.order_date
              AND retail_orders.payload->>'$.classification'='REVIEW'
              AND retail_orders.payload->>'$.reason'='%s'
              AND incoming.payload->>'$.source'=retail_orders.payload->>'$.source'
              AND incoming.payload->>'$.reason'<>retail_orders.payload->>'$.reason'),
          incoming.payload,IF(incoming.so_id=retail_orders.so_id AND incoming.order_date=retail_orders.order_date
              AND ((incoming.payload->>'$.buyerKey') <=> (retail_orders.payload->>'$.buyerKey'))
              AND JSON_CONTAINS_PATH(incoming.payload,'one','$.buyerAccount')=1
              AND (
                ((incoming.modified_at,incoming.modified_ts)=(retail_orders.modified_at,retail_orders.modified_ts)
                  AND (JSON_CONTAINS_PATH(retail_orders.payload,'one','$.buyerAccount')=0
                    OR (retail_orders.payload->>'$.buyerAccount'='' AND incoming.payload->>'$.buyerAccount'<>'')))
                OR (JSON_CONTAINS_PATH(retail_orders.payload,'one','$.buyerAccount')=0
                  AND retail_orders.payload->>'$.buyerKey' REGEXP '^[a-f0-9]{64}$'
                  AND incoming.payload->>'$.buyerAccount'<>'')
              ),
            JSON_SET(retail_orders.payload,'$.buyerAccount',JSON_EXTRACT(incoming.payload,'$.buyerAccount')),
            retail_orders.payload)),
        modified_ts=IF((incoming.modified_at,incoming.modified_ts)>(retail_orders.modified_at,retail_orders.modified_ts),incoming.modified_ts,retail_orders.modified_ts),
        modified_at=GREATEST(incoming.modified_at,retail_orders.modified_at)
      """.formatted(RetailOrderMapper.UNVERIFIED_SOURCE);
}
