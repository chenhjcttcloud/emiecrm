package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class RetailShopService {
  private static final Set<String> SALE_STATUSES = Set.of("WaitConfirm", "WaitFConfirm", "WaitOuterSent", "Delivering", "Sent");
  private final CrmRepository db;
  private final JushuitanClient client;
  private final RetailSyncService sync;
  private final TransactionTemplate tx;
  private final String environment;

  public RetailShopService(CrmRepository db, JushuitanClient client, RetailSyncService sync,
      PlatformTransactionManager manager, @Value("${CRM_JST_ENV:sandbox}") String environment) {
    this.db = db;
    this.client = client;
    this.sync = sync;
    this.tx = new TransactionTemplate(manager);
    this.environment = environment;
  }

  public record Shop(String id, String name, String site, String acceptedSource, RetailMarket defaultMarket) {}

  static Set<String> saleStatuses(JsonNode value) {
    if (value == null || value.isMissingNode() || value.isNull()) return Set.of("Sent");
    require(value.isArray() && !value.isEmpty() && value.size() <= SALE_STATUSES.size(), "请选择至少一个计入销售的订单状态");
    var statuses = new LinkedHashSet<String>();
    for (var status : value) {
      require(status.isTextual() && SALE_STATUSES.contains(status.asText()) && statuses.add(status.asText()), "无效的销售订单状态");
    }
    return statuses;
  }

  private Shop shop(String id, String name, String site) {
    return new Shop(id, name, site, RetailOrderMapper.acceptedSource(site), RetailMarket.forSite(site));
  }

  private String managementId(Actor actor, JsonNode body) {
    actor.require("retail.read");
    actor.require("retail.manage");
    String id = JushuitanDocumentService.identifier(body.path("id"));
    require(!id.isBlank(), "请选择聚水潭线上店铺");
    if (!actor.scope().allows(environment, id)) throw new ApiException(403, "请选择已授权的店铺");
    return id;
  }

  public List<Shop> catalog(Actor actor) {
    actor.require("retail.read");
    actor.require("retail.manage");
    var result = new LinkedHashMap<String, Shop>();
    for (int page = 1; page <= 100; page++) {
      var response = client.query("/open/shops/query", Map.of("page_index", page, "page_size", 100));
      var data = response.path("data");
      if (!"0".equals(response.path("code").asText()) || !data.path("datas").isArray()
          || !data.path("has_next").isBoolean()) throw new ApiException(502, "聚水潭店铺查询失败，请稍后重试");
      for (var item : data.path("datas")) {
        String id = JushuitanDocumentService.identifier(item.path("shop_id"));
        String name = item.path("shop_name").asText("").strip();
        String site = item.path("shop_site").asText("").strip();
        if (id.isBlank() || !actor.scope().allows(environment, id) || name.isEmpty() || name.length() > 191
            || site.isEmpty() || site.length() > 100 || Set.of("线下店铺", "B2B").contains(site)
            || Set.of("0", "false").contains(item.path("enabled").asText())) continue;
        var entry = shop(id, name, site);
        var previous = result.put(id, entry);
        require(previous == null || previous.equals(entry), "聚水潭返回冲突的店铺资料，请刷新");
      }
      if (!data.path("has_next").booleanValue()) return List.copyOf(result.values());
    }
    throw new ApiException(502, "聚水潭店铺分页未结束");
  }

  public ObjectNode shops(Actor actor) {
    actor.require("retail.read");
    var response = db.object().put("environment", environment)
        .put("canManage", actor.permissions().contains("retail.manage"));
    var shops = response.putArray("shops");
    for (var row : db.rows("""
        SELECT shop_id,name,site,owner,enabled,revision,sale_statuses,market_mode,sync_payload FROM retail_shops
          WHERE environment=? ORDER BY enabled DESC,name,shop_id
        """, environment)) {
      String id = row.get("shop_id").toString();
      if (!actor.scope().allows(environment, id)) continue;
      String site = row.get("site").toString();
      String mode = row.get("market_mode").toString();
      ObjectNode entry = db.tree(shop(id, row.get("name").toString(), site)).deepCopy();
      entry.put("marketMode", mode).put("market", RetailMarket.resolve(site, mode).name());
      entry.put("owner", row.get("owner").toString()).put("enabled", ((Number)row.get("enabled")).intValue() == 1)
          .put("revision", ((Number)row.get("revision")).longValue());
      entry.set("saleStatuses", db.tree(saleStatuses(db.parse(Objects.toString(row.get("sale_statuses"), null)))));
      entry.set("sync", sync.status(db.parse(Objects.toString(row.get("sync_payload"), null))));
      shops.add(entry);
    }
    return response;
  }

  public void save(Actor actor, JsonNode body) {
    String id = managementId(actor, body);
    require(body.path("enabled").isBoolean() && body.path("revision").isIntegralNumber()
        && body.path("revision").canConvertToLong() && body.path("revision").asLong() >= 0, "零售店铺设置无效");
    String owner = body.path("owner").asText("").strip();
    require((!body.has("owner") || body.path("owner").isTextual()) && owner.length() <= 100
        && owner.chars().noneMatch(Character::isISOControl), "请检查负责人姓名");
    long revision = body.path("revision").longValue();
    boolean enabled = body.path("enabled").booleanValue();
    String marketMode = body.has("marketMode") ? body.path("marketMode").asText("") : null;
    require(marketMode == null || Set.of("AUTO", "DOMESTIC", "OVERSEAS").contains(marketMode), "请选择有效的客户市场");
    if (body.has("saleStatuses")) require(!body.path("saleStatuses").isNull(), "请选择计入销售的订单状态");
    String statuses = body.has("saleStatuses") ? db.encode(db.tree(saleStatuses(body.path("saleStatuses")))) : null;
    // Recheck the upstream shop on enrollment and activation. Disabling must also work during outages.
    var current = enabled || revision == 0 ? catalog(actor).stream().filter(s -> id.equals(s.id())).findFirst()
        .orElseThrow(() -> new ApiException("店铺已停用或不在可接入的聚水潭店铺中")) : null;
    try {
      tx.executeWithoutResult(transaction -> {
        if (revision == 0) {
          db.jdbc().update("""
              INSERT INTO retail_shops(environment,shop_id,name,site,owner,enabled,sale_statuses,market_mode) VALUES(?,?,?,?,?,?,?,?)
              """, environment, id, current.name(), current.site(), owner, enabled, statuses, Objects.requireNonNullElse(marketMode,"AUTO"));
        } else {
          int count = db.jdbc().update("""
              UPDATE retail_shops SET name=COALESCE(?,name),owner=?,enabled=?,sale_statuses=COALESCE(?,sale_statuses),
                  market_mode=COALESCE(?,market_mode),revision=revision+1,next_sync=0,
                  sync_payload=JSON_REMOVE(sync_payload,'$.status','$.error','$.claim')
              WHERE environment=? AND shop_id=? AND revision=? AND (? IS NULL OR site=?)
              """, current == null ? null : current.name(), owner, enabled, statuses, marketMode, environment, id, revision,
              current == null ? null : current.site(), current == null ? null : current.site());
          if (count != 1) throw new ApiException(409, "店铺设置或来源平台已变化，请刷新后核对");
        }
        var details = db.object().put("enabled", enabled).put("owner", owner).put("revision", revision+1);
        if (marketMode != null) details.put("marketMode", marketMode);
        if (statuses != null) details.set("saleStatuses", db.parse(statuses));
        audit(actor, "保存零售店铺", id, details);
        if (statuses != null && RetailReportService.FLAGSHIP_SHOP_ID.equals(id))
          db.publish(new SalesTargetUpdates.Changed());
      });
    } catch (DuplicateKeyException e) {
      throw new ApiException(409, "此店铺已接入，请刷新后核对");
    }
  }

  public void request(Actor actor, JsonNode body) {
    String id = managementId(actor, body);
    tx.executeWithoutResult(transaction -> {
      sync.request(id);
      audit(actor, "请求同步零售订单", id, db.object());
    });
  }

  private void audit(Actor actor, String action, String id, ObjectNode details) {
    db.audit(actor.name(), action, details.put("shopId", id).put("environment", environment));
  }
}
