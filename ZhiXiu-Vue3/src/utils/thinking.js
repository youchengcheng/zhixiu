/**
 * 根据用户提问生成等待首字阶段的思考文案。
 *
 * 后端处理一条提问会依次做：理解意图、检索知识或查询业务数据、组织回答、核对引用。
 * 这里用提问里的关键词把这几步说清楚，让提示内容跟着提问变化，而不是永远三句固定文案。
 */

// 设备与故障词：命中后说明更具体的「正在检索什么」
const EQUIPMENT_WORDS = [
  '马桶', '水龙头', '下水道', '地漏', '热水器', '空调', '照明', '灯',
  '窗户', '门锁', '入户门', '墙面', '漏水', '渗水', '堵塞', '跳闸',
  '电路', '水管', '暖气', '油烟机', '洗衣机', '冰箱', '花洒', '角阀'
]

// 数据查询词：命中后按「查询业务数据」描述
const QUERY_WORDS = [
  '工单', '查询', '统计', '排行', '本周', '本月', '今天', '昨天', '上周',
  '完成', '进度', '状态', '多少', '几个', '哪些', '负载', '公告', '反馈',
  '业主', '师傅', '评分', '满意度'
]

// 办理动作词：命中后按「确认办理条件」描述
const OPERATION_WORDS = [
  '审核', '通过', '驳回', '派单', '改派', '取消', '评价', '回复', '批量', '恢复'
]

/**
 * 取提问里第一个命中的关键词。
 *
 * @param {string} text 用户原话
 * @param {string[]} words 待匹配的词表
 * @returns {string} 命中的词，未命中返回空串
 */
function firstMatch(text, words) {
  return words.find((word) => text.includes(word)) || ''
}

/**
 * 截取提问摘要，用于「正在理解xxx」这一句。
 *
 * @param {string} text 用户原话
 * @returns {string} 最多 14 个字，过长时补省略号
 */
function excerpt(text) {
  // 换行会打断提示语，统一压成空格
  const flat = String(text || '').replace(/\s+/g, ' ').trim()
  if (!flat) return ''
  return flat.length > 14 ? flat.slice(0, 14) + '…' : flat
}

/**
 * 生成等待首字时依次展示的文案。
 *
 * @param {string} question 用户这次的提问，用于生成与问题相关的描述
 * @param {'chat' | 'draft' | 'concierge'} preset 场景：普通问答 / 整理草稿 / 全局管家
 * @returns {string[]} 按顺序展示的文案，轮播放完停在最后一句
 */
export function buildThinkingPhrases(question, preset = 'chat') {
  // 整理草稿是固定流程，直接按提取、补齐、生成的顺序说明
  if (preset === 'draft') {
    return ['正在回看你描述的故障…', '正在提取报修类型与故障现象…', '正在补齐缺失信息…', '正在生成报修草稿…']
  }

  const text = String(question || '')
  const summary = excerpt(text)
  const equipment = firstMatch(text, EQUIPMENT_WORDS)
  const operation = firstMatch(text, OPERATION_WORDS)
  const query = firstMatch(text, QUERY_WORDS)

  // 第一句始终复述提问，让用户确认助手理解的是哪个问题
  const phrases = [summary ? `正在理解「${summary}」…` : '正在理解你的问题…']

  if (operation) {
    // 办理类：先确认条件，再生成预览，最后核对权限
    phrases.push(`正在确认「${operation}」的办理条件…`, '正在生成办理预览…', '正在核对权限与影响范围…')
  } else if (query) {
    // 查询类：说明正在查什么，再整理结果
    phrases.push(preset === 'concierge' ? `正在查询与「${query}」相关的数据…` : `正在查询「${query}」相关的记录…`,
      '正在整理查询结果…', '正在核对数据口径…')
  } else {
    // 咨询类：说明正在检索哪个设备的维修知识
    phrases.push(equipment ? `正在检索「${equipment}」相关的维修知识…` : '正在检索相关的维修知识…',
      '正在组织排查建议…', '正在核对引用与表述…')
  }

  return phrases
}
