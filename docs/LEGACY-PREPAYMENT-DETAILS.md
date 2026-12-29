# 历史预收款原单资料

此补充导入对照旧飞书应用的已批准预收款。原始订单、原图片和子表只供查阅。它不创建业务订单、收款或核销，不触发飞书审批，不修改客户余额、原有订单、人员权限和店铺归属。

## 核对来源

- 使用同一应用的主表原始 JSON、对象字段定义、已核验原图 ZIP、原归档清单及最新导出的订单信息、订单信息明细表、收款明细表。保留原件与 SHA-256，操作目录限维护人员读取。
- 运行 `python3 -B tools/legacy-prepayments/prepare.py --help` 查看输入选项。生成全新私有目录后，用同一组参数加 `--verify-only` 重算清单及逐文件核验。明细核验报告与三个源表一同保存。勿把数据文件放入仓库、静态目录、构建上下文或发布日志。
- 143 张已批准原单含 142 张历史归档和 1 张已关联业务单。逐单以旧应用 ID 与旧单号核对。每单的商品行在原表里只有小计 0，品名、规格、数量、单价及成本为空。保留按列排序的源值，包括两个同名规格列。有一行收款无订单号，无可靠关联时不匹配。旧主表回款状态不能替代分笔收款。
- 备注保留空格和换行，空金额保持空。收款方式按源选项解析。原图按订单和原顺序读取，保留原名和原件。格式依据文件内容判断。原始应用令牌和头像临时地址不进入补充资料。

## 上线与复核

1. 保留完整数据库和配置备份，先在独立测试库完成结构初始化和导入演练。主应用启动时只增加 `legacy_prepayment_sources` 及 `legacy_prepayment_files`。已有归档在未导入时仍能读取。
2. 在目标服务的数据库环境中用相同的 JAR 执行下列命令。分别传入预先核验的主表 JSON SHA-256 和 `manifest.json` SHA-256，目录内应只有清单和 `files/` 下以内容摘要命名的图片。
   
   ```sh
   java -Dloader.main=com.emie.crm.tools.LegacyPrepaymentDetailsImport -cp /app/crm.jar org.springframework.boot.loader.launch.PropertiesLauncher preview "$SOURCE" "$CRM_DB_NAME" "$CRM_JST_ENV" "$SOURCE_SHA"
   java -Dloader.main=com.emie.crm.tools.LegacyPrepaymentDetailsImport -cp /app/crm.jar org.springframework.boot.loader.launch.PropertiesLauncher commit "$SOURCE" "$CRM_DB_NAME" "$CRM_JST_ENV" "$SOURCE_SHA" "$MANIFEST_SHA"
   java -Dloader.main=com.emie.crm.tools.LegacyPrepaymentDetailsImport -cp /app/crm.jar org.springframework.boot.loader.launch.PropertiesLauncher verify "$SOURCE" "$CRM_DB_NAME" "$CRM_JST_ENV" "$SOURCE_SHA" "$MANIFEST_SHA"
   ```
3. 仅在预览的版本、单据、备注、分笔、附件及摘要均一致后提交。一次事务写入两张资料表和一条审计。相同清单重复执行只复核，不覆盖。遇到中断先核查审计及 verify 结果。不得用旧备份覆盖期间发生的业务。
4. 验收须比对原文、文件摘要、历史号与原单关联，复查历史原单与现行账目分开。页面和原图都按当前账号的订单可见范围返回，未分配记录只对全公司范围可见。原图入口不使用通用资产路径。验证越权、撤权、人员视角和匿名访问。保留审计，移除服务容器内的临时副本。
