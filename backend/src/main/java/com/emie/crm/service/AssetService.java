package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Image bytes live separately from the business document, in the existing backed-up database. */
@Service
public class AssetService {
  public static final String PREFIX = "/api/assets/";
  private static final int MAX = 5 * 1024 * 1024;
  private final CrmRepository db;
  private String indexedRevision;
  private Set<String> restrictedUrls = Set.of();

  public AssetService(CrmRepository db) { this.db = db; }

  public record Asset(String contentType, byte[] content) {}

  private String imageType(byte[] bytes) {
    require(bytes.length > 0 && bytes.length <= MAX, "图片须大于零且不能超过5MB");
    if (bytes.length >= 8 && Arrays.equals(Arrays.copyOf(bytes, 8), new byte[]{(byte)137,80,78,71,13,10,26,10})) return "image/png";
    if (bytes.length >= 3 && bytes[0] == (byte)255 && bytes[1] == (byte)216 && bytes[2] == (byte)255) return "image/jpeg";
    if (bytes.length >= 6 && (new String(bytes, 0, 6, java.nio.charset.StandardCharsets.US_ASCII).equals("GIF89a")
        || new String(bytes, 0, 6, java.nio.charset.StandardCharsets.US_ASCII).equals("GIF87a"))) return "image/gif";
    if (bytes.length >= 12 && new String(bytes, 0, 4, java.nio.charset.StandardCharsets.US_ASCII).equals("RIFF")
        && new String(bytes, 8, 4, java.nio.charset.StandardCharsets.US_ASCII).equals("WEBP")) return "image/webp";
    throw new com.emie.crm.common.exception.ApiException("仅支持PNG、JPEG、GIF和WebP图片");
  }

  @Transactional
  public String store(byte[] content) {
    String type = imageType(content);
    try {
      String id = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
      db.jdbc().update("INSERT IGNORE INTO assets(id,content_type,content) VALUES(?,?,?)", id, type, content);
      return PREFIX + id;
    } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
  }

  public Asset read(String id) {
    require(id.matches("[a-f0-9]{64}"), "图片地址无效");
    var rows = db.jdbc().queryForList("SELECT content_type,content FROM assets WHERE id=?", id);
    if (rows.isEmpty()) throw new com.emie.crm.common.exception.ApiException(404, "图片不存在");
    return new Asset(rows.getFirst().get("content_type").toString(), (byte[]) rows.getFirst().get("content"));
  }

  @Transactional(readOnly = true)
  public Asset read(String id, Actor actor) {
    require(id.matches("[a-f0-9]{64}"), "图片地址无效");
    actor.requireOrderRead();
    if (!actor.permissions().contains("business.read")) {
      for (var order : TaxOrderAccess.visibleState(db.state(false), actor).path("orders")) {
        if (order.hasNonNull("deletedAt")) continue;
        for (var image : order.path("attachments"))
          if ((PREFIX + id).equals(image.path("url").asText())) return read(id);
      }
      throw new ApiException(404, "图片不存在");
    }
    if (actor.shopRestricted()) requireShopVisible(Set.of(PREFIX + id), actor, null);
    else if (!actor.canDeclareOverseasTax()) {
      String url = PREFIX + id;
      var restricted = restrictedUrls(null);
      if (restricted.contains(url) && !(actor.canViewOverseasTax() && currentTaxAttachment(actor, url)))
        requireVisible(url, restricted);
    }
    return read(id);
  }

  // A finance viewer may open the current order's attachments. Do not relax the
  // historical snapshot or attachment-reuse checks when granting this read.
  private boolean currentTaxAttachment(Actor actor, String url) {
    for (var order : db.state(false).path("orders")) {
      if (!TaxOrderAccess.readOnlyTaxOrder(order, actor)) continue;
      for (var image : order.path("attachments")) if (url.equals(image.path("url").asText())) return true;
    }
    return false;
  }

  public void requireVisibleAttachments(JsonNode attachments, Actor actor) {
    requireVisibleAttachments(attachments, actor, null);
  }

  /** Check the existing references before a client can attach an otherwise private URL to a public record. */
  public void requireVisibleAttachments(JsonNode attachments, Actor actor, JsonNode storedState) {
    if (attachments == null || !attachments.isArray() || attachments.isEmpty()) return;
    if (actor.shopRestricted()) {
      var urls = new HashSet<String>();
      for (var image : attachments) {
        String url = image.path("url").asText();
        if (url.startsWith(PREFIX)) urls.add(url);
      }
      if (!urls.isEmpty()) requireShopVisible(urls, actor, storedState);
      return;
    }
    if (actor.canDeclareOverseasTax()) return;
    var restricted = restrictedUrls(storedState);
    for (var image : attachments) requireVisible(image.path("url").asText(), restricted);
  }

  // The tax-only cache is shared between users. A shop decision must never populate or reuse it.
  private void requireShopVisible(Set<String> requested, Actor actor, JsonNode storedState) {
    var state = storedState == null ? db.state(false) : storedState;
    var visible = TaxOrderAccess.visibleIds(state, actor);
    var hidden = new HashSet<String>();
    var shared = new HashSet<String>();
    for (var product : state.path("products")) shared.add(product.path("image").asText());
    for (var order : state.path("orders"))
      collectUrls(order, visible.contains(order.path("id").asText()) ? shared : hidden);
    if (shared.containsAll(requested)) return;
    for (var row : db.rows("""
        SELECT JSON_EXTRACT(payload,'$.orderSnapshot','$.history[*].orderSnapshot') AS snapshots
          FROM feishu_order_approvals WHERE LOCATE('/api/assets/',payload)>0
        UNION ALL SELECT JSON_ARRAY(JSON_EXTRACT(payload,'$.oldOrder'))
          FROM order_revisions WHERE LOCATE('/api/assets/',payload)>0
        """)) {
      for (var order : db.parse(Objects.toString(row.get("snapshots"), null)))
        collectUrls(order, visible.contains(order.path("id").asText()) && TaxOrderAccess.visible(order, actor) ? shared : hidden);
    }
    // Proposed images are not on the live order until approval. Keep both sides of each
    // request subject to the order's current shop grants, including after rejection.
    for (var row : db.rows("""
        SELECT order_id, JSON_EXTRACT(payload,'$.previousAttachments','$.attachments') AS images
          FROM feishu_order_notes_approvals WHERE LOCATE('/api/assets/',payload)>0
        """)) {
      var urls = visible.contains(row.get("order_id")) ? shared : hidden;
      for (var images : db.parse(Objects.toString(row.get("images"), null)))
        for (var image : images) urls.add(image.path("url").asText());
    }
    var access = new ReceiptVisibility(db, actor, visible);
    for (var row : db.rows("""
        SELECT payload FROM receipts WHERE LOCATE('/api/assets/',payload)>0
        UNION ALL SELECT payload FROM legacy_history_receipts WHERE LOCATE('/api/assets/',payload)>0
        UNION ALL SELECT payload FROM feishu_receipt_approvals WHERE LOCATE('/api/assets/',payload)>0
        """)) {
      var record = db.parse(row.get("payload").toString());
      if (record.has("allocations")) {
        collectUrls(record, TaxOrderAccess.visibleBatch(record, visible) ? shared : hidden);
      } else {
        for (var image : record.path("attachments")) {
          String url = image.path("url").asText();
          boolean allowed = visible.contains(record.path("order").asText()) && access.voucherVisible(record, url);
          (allowed ? shared : hidden).add(url);
        }
      }
    }
    for (var url : requested)
      if (hidden.contains(url) && !shared.contains(url)) throw new ApiException(404, "图片不存在");
  }

  private static void collectUrls(JsonNode document, Set<String> urls) {
    for (var image : document.path("attachments")) urls.add(image.path("url").asText());
  }

  // Image content is deduplicated. Keep shared products, ordinary orders and newly uploaded files usable.
  // Only index persisted snapshots and invalidate on every business revision, including backup restore.
  private Set<String> restrictedUrls(JsonNode storedState) {
    String revision = storedState == null
        ? db.jdbc().queryForObject("SELECT revision_value FROM state WHERE id=1", String.class)
        : storedState.path("revision").asText(null);
    synchronized (this) {
      if (revision != null && revision.equals(indexedRevision)) return restrictedUrls;
      var state = storedState == null ? db.state(false) : storedState;
      var hidden = new HashSet<String>();
      var shared = new HashSet<String>();
      for (var order : state.path("orders")) indexAttachments(order, hidden, shared);
      // Prior submission rounds can still reference a replaced attachment after a rejection.
      for (var row : db.rows("""
          SELECT JSON_EXTRACT(payload,'$.orderSnapshot','$.history[*].orderSnapshot') AS snapshots
          FROM feishu_order_approvals WHERE LOCATE('/api/assets/',payload)>0
          """)) {
        for (var order : db.parse(Objects.toString(row.get("snapshots"), null))) indexAttachments(order, hidden, shared);
      }
      for (var product : state.path("products")) hidden.remove(product.path("image").asText());
      hidden.removeAll(shared);
      if (storedState == null) {
        indexedRevision = state.path("revision").asText(null);
        restrictedUrls = Set.copyOf(hidden);
      }
      return hidden;
    }
  }

  private static void indexAttachments(JsonNode order, Set<String> hidden, Set<String> shared) {
    var urls = BusinessService.isTaxDeclaration(order) ? hidden : shared;
    for (var image : order.path("attachments")) {
      String url = image.path("url").asText();
      if (url.startsWith(PREFIX)) urls.add(url);
    }
  }

  private void requireVisible(String url, Set<String> restricted) {
    if (!restricted.contains(url)) return;
    // Pending receipt approvals have an independent lifecycle, so check vouchers only on a restricted match.
    if (db.rows("""
        SELECT 1 FROM receipts WHERE JSON_SEARCH(payload,'one',?,NULL,'$.attachments[*].url') IS NOT NULL
        UNION ALL SELECT 1 FROM legacy_history_receipts WHERE JSON_SEARCH(payload,'one',?,NULL,'$.attachments[*].url') IS NOT NULL
        UNION ALL SELECT 1 FROM feishu_receipt_approvals WHERE JSON_SEARCH(payload,'one',?,NULL,'$.attachments[*].url') IS NOT NULL
        UNION ALL SELECT 1 FROM order_revisions WHERE JSON_SEARCH(payload,'one',?,NULL,'$.oldOrder.attachments[*].url') IS NOT NULL
        LIMIT 1
        """, url, url, url, url).isEmpty()) throw new ApiException(404, "图片不存在");
  }

  private void images(JsonNode state, java.util.function.BiConsumer<ObjectNode, String> action) {
    for (var product : state.path("products")) action.accept((ObjectNode) product, "image");
    for (var order : state.path("orders"))
      for (var attachment : order.path("attachments")) {
        require(attachment.isObject(), "附件格式无效");
        action.accept((ObjectNode) attachment, "url");
      }
  }

  private byte[] decode(String data) {
    try { return Base64.getDecoder().decode(data); }
    catch (IllegalArgumentException e) { throw new com.emie.crm.common.exception.ApiException("图片编码无效"); }
  }

  public void externalize(JsonNode state) {
    var referenced = new HashSet<String>();
    images(state, (node, key) -> {
      String url = node.path(key).asText("");
      if (url.startsWith("data:image/")) {
        int comma = url.indexOf(',');
        require(comma > 0 && url.substring(0, comma).endsWith(";base64"), "图片编码无效");
        node.put(key, store(decode(url.substring(comma + 1))));
      } else if (url.startsWith(PREFIX)) {
        String id = url.substring(PREFIX.length());
        require(id.matches("[a-f0-9]{64}"), "图片地址无效");
        referenced.add(id);
      } else require(url.isBlank(), "请通过上传图片添加附件");
    });
    // Validate references in batches instead of one round trip per image while holding the state lock.
    var ids = new ArrayList<>(referenced);
    for (int start = 0; start < ids.size(); start += 1000) {
      var batch = ids.subList(start, Math.min(start + 1000, ids.size()));
      String placeholders = String.join(",", Collections.nCopies(batch.size(), "?"));
      Long count = db.jdbc().queryForObject("SELECT COUNT(*) FROM assets WHERE id IN (" + placeholders + ")", Long.class, batch.toArray());
      require(count != null && count == batch.size(), "图片不存在，请重新上传");
    }
  }

  public Map<String, Object> backup(JsonNode state) {
    var result = new LinkedHashMap<String, Object>();
    images(state, (node, key) -> {
      String url = node.path(key).asText("");
      if (url.startsWith(PREFIX) && !result.containsKey(url.substring(PREFIX.length()))) {
        String id = url.substring(PREFIX.length());
        var asset = read(id);
        result.put(id, Map.of("contentType", asset.contentType(), "data", Base64.getEncoder().encodeToString(asset.content())));
      }
    });
    return result;
  }

  /** Frozen approval snapshots and receipt vouchers can outlive editable order attachments. */
  public Map<String, Object> backup(JsonNode state, Collection<JsonNode> receipts,
      Collection<JsonNode> approvals, Collection<JsonNode> receiptApprovals) {
    var result = new LinkedHashMap<String, Object>(backup(state));
    for (var documents : List.of(receipts, approvals, receiptApprovals))
      for (var document : documents) evidenceImages(document, (node, key) -> {
        String url = node.path(key).asText("");
        if (url.startsWith(PREFIX)) {
          String id = url.substring(PREFIX.length());
          if (!result.containsKey(id)) {
            var asset = read(id);
            result.put(id, Map.of("contentType", asset.contentType(), "data", Base64.getEncoder().encodeToString(asset.content())));
          }
        }
      });
    return result;
  }

  private void evidenceImages(JsonNode document, java.util.function.BiConsumer<ObjectNode, String> action) {
    var pending = new ArrayDeque<JsonNode>();
    pending.add(document);
    while (!pending.isEmpty()) {
      var current = pending.removeFirst();
      if (current.isArray()) current.forEach(pending::addLast);
      else if (current.isObject()) current.fields().forEachRemaining(field -> {
        if (field.getKey().equals("attachments")) {
          var attachments = field.getValue();
          if (attachments.isNull()) return;
          require(attachments.isArray(), "附件格式无效");
          for (var image : attachments) {
            require(image.isObject(), "附件格式无效");
            action.accept((ObjectNode) image, "url");
          }
        } else if (field.getValue().isContainerNode()) pending.addLast(field.getValue());
      });
    }
  }

  /** Validate restored immutable references without rewriting approval payloads or receipt records. */
  public void validateEvidence(JsonNode... documents) {
    var referenced = new HashSet<String>();
    for (var document : documents) evidenceImages(document, (node, key) -> {
      var raw = node.path(key);
      require(raw.isMissingNode() || raw.isNull() || raw.isTextual(), "附件地址格式无效");
      String url = raw.asText("");
      if (url.startsWith(PREFIX)) {
        String id = url.substring(PREFIX.length());
        require(id.matches("[a-f0-9]{64}"), "图片地址无效");
        referenced.add(id);
      } else if (url.startsWith("data:image/")) {
        int comma = url.indexOf(',');
        require(comma > 0 && url.substring(0, comma).endsWith(";base64"), "图片编码无效");
        imageType(decode(url.substring(comma + 1)));
      } else require(url.isBlank(), "请通过上传图片添加附件");
    });
    var ids = new ArrayList<>(referenced);
    for (int start = 0; start < ids.size(); start += 1000) {
      var batch = ids.subList(start, Math.min(start + 1000, ids.size()));
      String placeholders = String.join(",", Collections.nCopies(batch.size(), "?"));
      Long count = db.jdbc().queryForObject("SELECT COUNT(*) FROM assets WHERE id IN (" + placeholders + ")", Long.class, batch.toArray());
      require(count != null && count == batch.size(), "图片不存在，请重新上传");
    }
  }

  public void restore(JsonNode assets) {
    require(assets.isMissingNode() || assets.isObject(), "附件备份格式无效");
    assets.fields().forEachRemaining(entry -> {
      String url = store(decode(entry.getValue().path("data").asText()));
      require(url.equals(PREFIX + entry.getKey()), "附件备份校验失败");
    });
  }
}
