package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.emie.crm.security.AuthService;
import com.emie.crm.security.FeishuApprovalClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Match a Feishu decision to its original submitter, template and frozen fields. */
record FeishuChangeVerification(CrmRepository db, FeishuApprovalClient client, ObjectMapper mapper) {
  static boolean sameFields(JsonNode left, JsonNode right) {
    // MySQL JSON may round-trip a decimal as another numeric node type.
    return left.equals((a,b) -> a.isNumber() && b.isNumber()
        ? a.decimalValue().compareTo(b.decimalValue()) : a.equals(b) ? 0 : 1, right);
  }

  ObjectNode formOptions(JsonNode definition) {
    var result = mapper.createObjectNode();
    JsonNode widgets = definition.path("form");
    if (widgets.isTextual()) widgets = db.parse(widgets.asText());
    collectOptions(widgets, result);
    return result;
  }

  private void collectOptions(JsonNode widgets, ObjectNode result) {
    for (var widget : widgets) {
      if ("radioV2".equals(widget.path("type").asText())) {
        var options = result.putObject(widget.path("id").asText());
        for (var option : widget.path("option"))
          options.put(option.path("value").asText(option.path("key").asText()), option.path("text").asText());
      }
      if (widget.path("children").isArray()) collectOptions(widget.path("children"), result);
    }
  }

  /** Feishu enriches widgets with name/ext and expands radio labels; those are presentation only. */
  boolean formMatches(JsonNode frozen, JsonNode remote) {
    try {
      if (remote.isTextual()) remote = db.parse(remote.asText());
      return widgetsMatch(frozen.path("form"), remote, frozen.path("formOptions"));
    } catch (RuntimeException invalid) { return false; }
  }

  private boolean widgetsMatch(JsonNode expected, JsonNode actual, JsonNode options) {
    if (!expected.isArray() || !actual.isArray()) return false;
    Map<String, JsonNode> widgets = new HashMap<>();
    for (var widget : actual) {
      String id = widget.path("id").asText();
      if (id.isBlank() || widgets.put(id, widget) != null) return false;
    }
    Set<String> expectedIds = new HashSet<>();
    for (var value : expected) {
      String id = value.path("id").asText();
      if (id.isBlank() || !expectedIds.add(id)) return false;
      var counterpart = widgets.get(id);
      if (counterpart == null || !value.path("type").equals(counterpart.path("type"))) return false;
      String type = value.path("type").asText();
      if ("fieldList".equals(type)) {
        var left = value.path("value"); var right = counterpart.path("value");
        if (!left.isArray() || !right.isArray() || left.size() != right.size()) return false;
        for (int i = 0; i < left.size(); i++) if (!widgetsMatch(left.get(i), right.get(i), options)) return false;
      } else if ("number".equals(type) || "amount".equals(type)) {
        if (new BigDecimal(value.path("value").asText()).compareTo(new BigDecimal(counterpart.path("value").asText())) != 0) return false;
        if ("amount".equals(type)) {
          String currency = counterpart.path("currency").asText(counterpart.path("ext").path("currency").asText());
          if (!value.path("currency").asText("CNY").equals(currency)) return false;
        }
      } else if ("radioV2".equals(type)) {
        String selected = value.path("value").asText();
        String returned = counterpart.path("option").path("key").asText();
        if (returned.isBlank()) returned = counterpart.path("option").path("value").asText();
        if (returned.isBlank()) {
          returned = counterpart.path("value").asText();
          if (!selected.equals(returned)) {
            var choices = options.path(id);
            if (!choices.path(selected).isTextual() || !choices.path(selected).asText().equals(returned)) return false;
            int matches = 0;
            for (var label : choices) if (returned.equals(label.asText())) matches++;
            if (matches != 1) return false;
            returned = selected;
          }
        }
        if (!selected.equals(returned)) return false;
        String displayed = counterpart.path("value").asText();
        if (!selected.equals(displayed) && !options.path(id).path(selected).asText().equals(displayed)) return false;
      } else if ("contact".equals(type) && value.has("open_ids")) {
        var returned = counterpart.has("open_ids") ? counterpart.path("open_ids") : counterpart.path("value");
        if (!returned.isArray()) return false;
        var identities = mapper.createArrayNode();
        for (var member : returned) identities.add(member.isTextual() ? member.asText() : member.path("open_id").asText());
        if (!value.path("open_ids").equals(identities)) return false;
      } else if (!value.path("value").equals(counterpart.path("value"))) return false;
    }
    for (var entry : widgets.entrySet()) if (!expectedIds.contains(entry.getKey())) {
      var widget = entry.getValue();
      String type = widget.path("type").asText();
      if (!Set.of("text", "description").contains(type) && !emptyValue(widget.path("value"))) return false;
    }
    return true;
  }

  private static boolean emptyValue(JsonNode value) {
    return value.isMissingNode() || value.isNull() || (value.isTextual() && value.asText().isBlank())
        || ((value.isArray() || value.isObject()) && value.isEmpty());
  }

  // Authorization follows the first-save account, independent of owner names and aliases.
  record Binding(String user, String openId) {
    boolean matches(String name) { return !openId.isBlank() && user.equals(name); }
  }

  record Identities(Map<String, Binding> byAccount) {}

  static Identities identities(CrmRepository db, String appId) {
    var rows = db.rows("""
        SELECT p.name AS user_name,i.open_id FROM user_profiles p
        LEFT JOIN feishu_identities i ON i.app_id=? AND i.user_name=p.name
        WHERE p.status='启用'
        """, appId);
    var byAccount = new HashMap<String, Binding>();
    var ambiguous = new Binding("", "");
    for (var row : rows) {
      if (!(row.get("user_name") instanceof String user) || user.isBlank()) continue;
      var binding = new Binding(user, java.util.Objects.toString(row.get("open_id"), ""));
      byAccount.merge(user, binding, (a, b) -> ambiguous);
    }
    return new Identities(byAccount);
  }

  static String signerName(JsonNode order) { return order.path("owner").asText("").strip(); }

  static boolean administrator(Actor actor) { return "管理员".equals(actor.role()); }

  record Confirmation(String openId, String confirmedAs) {}

  // Only CRM edits can use administrator authority. A creator confirmation stays creator-only on replay.
  Confirmation requireConfirmation(JsonNode order, Actor actor, boolean edit) {
    require(client.identityReady(), "飞书审批应用尚未配置完成");
    String id = order.path("id").asText();
    if (!edit) return new Confirmation(OrderSubmitter.requireOpenId(db, client.appId(), id, actor.name()), "ORDER_CREATOR");
    var creator = OrderSubmitter.load(db, java.util.List.of(id)).get(id);
    boolean own = creator != null && creator.account().equals(actor.name());
    if (!own && !administrator(actor)) throw new ApiException(403, "仅原提交人或管理员可发起修改，请联系管理员核对建单记录");
    return new Confirmation(OrderSubmitter.requireBinding(db, client.appId(), actor.name()), own ? "ORDER_CREATOR" : "ADMIN");
  }

  void verifyConfirmation(JsonNode order, Actor actor, JsonNode frozen, boolean edit) {
    String authority = frozen.path("confirmedAs").asText("ORDER_CREATOR");
    var current = requireConfirmation(order, actor, edit && "ADMIN".equals(authority));
    require(authority.equals(current.confirmedAs()) && current.openId().equals(frozen.path("openId").asText()),
        "变更发起人的权限或飞书账号已变化，请重新核对");
  }

  Actor requester(String name, AuthService auth, OrderScopeService scopes) {
    var users = db.rows("""
        SELECT u.role,d.id AS department,d.name AS department_name FROM users u
        JOIN user_profiles p ON p.name=u.name AND p.status='启用'
        LEFT JOIN departments d ON d.id=p.department_id AND d.status='启用' WHERE u.name=?
        """, name);
    require(users.size() == 1, "变更发起人的账号已停用或不存在");
    var user = users.getFirst();
    String role = user.get("role").toString();
    String department = java.util.Objects.toString(user.get("department"), "");
    return new Actor(name, role, auth.permissions(role), "海外事业部".equals(user.get("department_name")),
        scopes.resolve(name, role, department), department);
  }

  String actorOpenId(Actor actor) {
    require(client.identityReady(), "飞书审批应用尚未配置完成");
    var rows = db.rows("""
        SELECT DISTINCT i.open_id FROM feishu_identities i
        JOIN user_profiles p ON p.name=i.user_name
        WHERE i.app_id=? AND i.user_name=? AND p.status='启用'
        """, client.appId(), actor.name());
    require(rows.size() == 1 && rows.getFirst().get("open_id") instanceof String
        && !rows.getFirst().get("open_id").toString().isBlank(), "当前用户尚未唯一绑定启用的飞书账号");
    return rows.getFirst().get("open_id").toString();
  }

  String ownerOpenId(JsonNode order, JsonNode definition) {
    if (!FeishuSalesApprovalForm.requiresOwnerIdentity(mapper, definition)) return "";
    String owner = order.path("owner").asText().strip();
    var rows = db.rows("""
        SELECT DISTINCT i.open_id FROM feishu_identities i
        JOIN user_profiles p ON p.name=i.user_name
        WHERE i.app_id=? AND p.status='启用' AND (i.user_name=? OR p.display_name=?)
        """, client.appId(), owner, owner);
    require(rows.size() == 1 && rows.getFirst().get("open_id") instanceof String
        && !rows.getFirst().get("open_id").toString().isBlank(), "签单人尚未唯一绑定启用的飞书账号");
    return rows.getFirst().get("open_id").toString();
  }

  void verifyInstance(JsonNode frozen, JsonNode instance, boolean recovered) {
    require(!instance.path("instance_code").asText().isBlank()
        && (recovered || frozen.path("instanceCode").asText().equals(instance.path("instance_code").asText()))
        && !frozen.path("approvalCode").asText().isBlank() && frozen.path("approvalCode").equals(instance.path("approval_code"))
        && !frozen.path("uuid").asText().isBlank() && frozen.path("uuid").asText().equalsIgnoreCase(instance.path("uuid").asText())
        && !frozen.path("openId").asText().isBlank() && frozen.path("openId").equals(instance.path("open_id")),
        "飞书变更审批实例、模板、UUID或发起人与原申请不匹配");
  }

  ObjectNode flow(JsonNode current) {
    if (current == null || current.path("instanceCode").asText().isBlank()) {
      var result = FeishuSalesApprovalFlow.empty(mapper, current == null ? "NOT_SUBMITTED" : current.path("status").asText());
      if (current != null && current.has("message")) result.set("message", current.path("message"));
      return result;
    }
    var instance = client.instance(current.path("instanceCode").asText());
    verifyInstance(current, instance, false);
    Map<String, String> names = new HashMap<>();
    for (var row : db.rows("""
        SELECT i.open_id,p.display_name FROM feishu_identities i
        JOIN user_profiles p ON p.name=i.user_name WHERE i.app_id=?
        """, client.appId()))
      if (row.get("open_id") instanceof String id && row.get("display_name") instanceof String name) names.put(id, name);
    var people = new HashSet<String>();
    participants(instance, people);
    try { names.putAll(client.userNames(people)); } catch (ApiException ignored) { }
    return FeishuSalesApprovalFlow.build(mapper, instance, names, task -> {
      var preview = client.previewAfter(current.path("instanceCode").asText(), task.path("id").asText(), task.path("open_id").asText());
      if (preview == null || !preview.isArray()) return preview;
      var future = new HashSet<String>();
      for (var node : preview) for (var id : node.path("user_id_list")) future.add(id.asText());
      try { names.putAll(client.userNames(future)); } catch (ApiException ignored) { }
      return preview;
    });
  }

  private static void participants(JsonNode node, Set<String> people) {
    if (node.isObject()) {
      if (!node.path("open_id").asText().isBlank()) people.add(node.path("open_id").asText());
      node.elements().forEachRemaining(child -> participants(child, people));
    } else if (node.isArray()) node.forEach(child -> participants(child, people));
  }
}
