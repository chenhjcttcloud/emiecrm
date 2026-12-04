// Historical automatic-overseas-approval live runner intentionally retired.
// The current workflow uses domestic native approval for imported orders;
// imported orders cannot be approved again overseas. Never replay this scenario.
throw new Error('旧版真实平台测试已停用：请使用隔离HTTP测试验证国内审批通过后同步为海外已批准订单、导入单不再海外订单审批的新流程。该脚本未读取凭据或发送请求。');
