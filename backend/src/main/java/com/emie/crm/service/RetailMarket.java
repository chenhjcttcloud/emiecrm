package com.emie.crm.service;

/** Sales market of a shop, independent of currency, source verification and buyer identity. */
enum RetailMarket {
  DOMESTIC, OVERSEAS, UNKNOWN;

  static RetailMarket forSite(String site) {
    return switch (site.strip()) {
      case "小红书", "头条放心购" -> DOMESTIC;
      case "TikTok", "TikTok全托管", "沃尔玛", "亚马逊国际站", "Temu", "Temu半托管" -> OVERSEAS;
      default -> UNKNOWN;
    };
  }

  static RetailMarket resolve(String site, String mode) {
    return switch (mode) {
      case "AUTO" -> forSite(site);
      case "DOMESTIC" -> DOMESTIC;
      case "OVERSEAS" -> OVERSEAS;
      default -> UNKNOWN;
    };
  }
}
