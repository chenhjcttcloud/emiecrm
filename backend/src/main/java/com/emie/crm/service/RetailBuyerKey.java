package com.emie.crm.service;

import com.emie.crm.repository.CrmRepository;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/** Stable within one installation, ERP environment and shop. The secret only travels in full DB backups. */
@Component
public class RetailBuyerKey {
  private final CrmRepository db;
  private volatile SecretKeySpec key;

  public RetailBuyerKey(CrmRepository db) { this.db = db; }

  private SecretKeySpec secret() {
    var current = key;
    if (current == null) {
      byte[] raw = db.jdbc().queryForObject("SELECT secret FROM retail_identity_secret WHERE id=1", byte[].class);
      if (raw == null || raw.length != 32) throw new IllegalStateException("缺少零售买家标识密钥");
      key = current = new SecretKeySpec(raw, "HmacSHA256");
    }
    return current;
  }

  public String digest(String environment, String shopId, String buyerId) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(secret());
      return HexFormat.of().formatHex(mac.doFinal((environment + ":" + shopId + ":" + buyerId)
          .getBytes(StandardCharsets.UTF_8)));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("无法生成零售买家编号", e);
    }
  }
}
