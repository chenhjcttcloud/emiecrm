package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Request-local exclusions for the sales dashboard. Custom keywords are literal substrings. */
record DashboardCustomerFilter(boolean excludeSam, List<String> keywords) {
  static final DashboardCustomerFilter NONE = new DashboardCustomerFilter(false, List.of());
  // Match Sam'sClub as in a "contains" rule. Keep bare Sams separate from names such as Samsung.
  private static final Pattern SAM = Pattern.compile("sam\\s*'\\s*s|(?<![a-z0-9])sams(?:club)?(?![a-z0-9])");

  DashboardCustomerFilter {
    require(keywords.size() <= 12, "最多添加 12 个客户名称关键词");
    keywords = keywords.stream().map(value -> {
      require(value != null && value.length() <= 48, "客户名称关键词最多 48 个字符");
      String keyword = normalize(value).strip();
      require(!keyword.isEmpty(), "请填写客户名称关键词");
      return keyword;
    }).distinct().toList();
  }

  boolean active() { return excludeSam || !keywords.isEmpty(); }

  boolean excludes(String name) {
    if (!active() || name.isBlank()) return false;
    String text = normalize(name);
    if (excludeSam && (text.contains("山姆") || SAM.matcher(text).find())) return true;
    return keywords.stream().anyMatch(text::contains);
  }

  private static String normalize(String text) {
    return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
        .replace('‘', '\'').replace('’', '\'').replace('`', '\'').replace('ʼ', '\'');
  }
}
