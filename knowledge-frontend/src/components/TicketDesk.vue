<script setup>
import { onBeforeUnmount, onMounted, ref } from 'vue';
import { ElMessage } from 'element-plus';

const props = defineProps({ api: Function, workspace: String });
const list = ref([]), current = ref(null), info = ref(null), busy = ref(false);
const page = ref(1), total = ref(0), error = ref(''), creating = ref(false);
const draft = ref({}), detail = ref(''), rootCause = ref(''), solution = ref(''), product = ref(''), version = ref('');
const stages = {
  OPEN: '待领取', ASSIGNED: '已领取', IN_PROGRESS: '处理中', PENDING_CUSTOMER: '等待用户',
  RESOLVED: '已解决', CLOSED: '已关闭', REOPENED: '已重开',
};
const transitions = {
  OPEN: ['IN_PROGRESS','CLOSED'], ASSIGNED: ['IN_PROGRESS','PENDING_CUSTOMER','RESOLVED'],
  IN_PROGRESS: ['PENDING_CUSTOMER','RESOLVED'], PENDING_CUSTOMER: ['IN_PROGRESS','RESOLVED'],
  RESOLVED: ['CLOSED','REOPENED'], CLOSED: ['REOPENED'], REOPENED: ['RESOLVED'],
};
const actions = { IN_PROGRESS: '开始处理', RESOLVED: '标记解决', PENDING_CUSTOMER: '等待用户', CLOSED: '关闭任务', REOPENED: '重开任务' };
const rag = {
  READY: '建议待确认',
  NO_EVIDENCE: '证据不足，已拒答',
  CONFLICT: '证据冲突，需人工裁决',
  PENDING: '检索中',
  DEGRADED: '检索服务故障降级（非无证据）',
  ADOPTED: '已采纳，效果待验证',
};
const decisionLabels = {
  NEED_CLARIFY: '等待补充信息',
  MANUAL_ESCALATED: '用户无法补充，已转人工',
  CONFLICT: '证据冲突，人工裁决',
  NO_EVIDENCE: '证据不足，已转人工',
  DEGRADED: '检索故障降级',
  READY: '文档建议就绪',
  ADOPTED: '已采纳文档建议',
  PENDING: '检索中',
  RESOLVED: '已解决',
  CLOSED: '已关闭',
};
const results = { TRIED: '已尝试', EFFECTIVE: '已确认有效', INEFFECTIVE: '无效' };
const scoreSources = { SEMANTIC: '语义相似度排序', DICE_FALLBACK: '词法相似度回退' };
const controller = new AbortController();
let poll, attempts = 0;
onBeforeUnmount(() => { clearTimeout(poll); controller.abort(); });

async function request(path, data, key) {
  const result = await props.api('/v2/tickets' + path, {
    method: data === undefined ? 'GET' : 'POST', data, idempotencyKey: key, signal: controller.signal,
  });
  return result.data;
}
async function run(task) {
  if (busy.value) return;
  clearTimeout(poll);
  busy.value = true;
  error.value = '';
  try { await task(); }
  catch (e) { if (!controller.signal.aborted) error.value = e.message; }
  finally { busy.value = false; }
}
async function select(id) {
  if (current.value?.id !== id) {
    detail.value = rootCause.value = solution.value = product.value = version.value = '';
    current.value = info.value = null;
    attempts = 0;
  }
  if (!id) return;
  const [ticket, diagnosis] = await Promise.all([request('/'+id), request('/'+id+'/diagnosis')]);
  if (ticket.workspaceId !== props.workspace) throw new Error('工作区已变化，请刷新。');
  current.value = ticket;
  info.value = diagnosis;
  if (ticket.ragStatus === 'PENDING' && attempts++ < 10 && !controller.signal.aborted) {
    poll = setTimeout(() => run(() => select(id)), 2000);
  }
}
async function load(id) {
  const data = await request('?workspaceId='+encodeURIComponent(props.workspace)+'&page='+page.value+'&size=10');
  list.value = data.records;
  total.value = Number(data.total);
  await select(id ?? list.value[0]?.id);
}
function create() {
  draft.value = {title:'', description:'', product:'', productVersion:'', priority:'P2_MEDIUM'};
  creating.value = true;
}
function submit() {
  run(async () => {
    const t = await request('', {...draft.value, workspaceId:props.workspace}, crypto.randomUUID());
    creating.value = false;
    page.value = 1;
    await load(t.id);
  });
}
function update(path, body = {}) {
  run(async () => {
    const id = current.value.id;
    await request('/'+id+'/'+path,body);
    attempts = 0;
    detail.value = rootCause.value = solution.value = '';
    ElMessage.success('任务已更新');
    await load(id);
  });
}
function feedback(outcome) {
  update('feedback', {
    version: current.value.version,
    outcome,
    rootCause: rootCause.value,
    solution: solution.value,
  });
}
function rateCase(caseItem, helpful) {
  run(async () => {
    const id = current.value.id;
    await request('/'+id+'/cases/'+caseItem.ticketId+'/feedback', { helpful, solutionRevision: caseItem.solutionRevision });
    ElMessage.success(helpful ? '已记录该经验复用有效，将影响后续排序' : '已记录该经验复用无效，将降低其排序');
    await select(id);
  });
}
function applyCaseDraft(caseItem) {
  if (caseItem.rootCause) rootCause.value = caseItem.rootCause;
  if (caseItem.solution) solution.value = caseItem.solution;
  ElMessage.info('已填入解决草稿，请核对当前环境并脱敏后再手动确认');
}
onMounted(() => run(() => load()));
</script>

<template>
  <header class="sd-page-header">
    <h2>支持任务</h2>
    <div>
      <el-button :disabled="busy" @click="run(() => load(current?.id))">刷新</el-button>
      <el-button type="primary" :disabled="busy" @click="create">提交故障</el-button>
    </div>
  </header>
  <el-alert v-if="error && !creating" :title="error" type="warning" :closable="false" />
  <div class="desk">
    <aside>
      <el-empty v-if="!list.length && !busy" description="当前工作区暂无任务" />
      <button v-for="item in list" :key="item.id" :class="{chosen:item.id===current?.id}"
        :disabled="busy" @click="run(() => select(item.id))">
        <strong>{{ item.title }}</strong><small>{{ stages[item.status] }} · {{ item.product || '产品待补充' }} {{ item.productVersion }}</small>
      </button>
      <el-pagination v-if="total>10" small layout="prev,pager,next" :disabled="busy" :total="total"
        v-model:current-page="page" @current-change="n => {page=n;run(() => load())}" />
    </aside>
    <article v-if="current && info">
      <small>{{ current.ticketNo }} · {{ stages[current.status] }} · {{ current.product || '未填写产品' }} {{ current.productVersion || '' }}</small>
      <h3>{{ current.title }}</h3>
      <p>{{ current.description }}</p>
      <el-button-group :disabled="busy">
        <el-button v-if="['OPEN','REOPENED'].includes(current.status)" @click="update('claim')">领取任务</el-button>
        <el-button v-for="s in transitions[current.status]" :key="s" @click="update('transition',{targetStatus:s})">{{ actions[s] }}</el-button>
      </el-button-group>
      <section v-if="info.question">
        <h4>补充诊断信息 · 第 {{ current.clarificationRounds + 1 }} / {{ info.maxClarificationRounds || 2 }} 轮</h4>
        <p>{{ info.question }}</p>
        <el-input v-if="!current.product" v-model="product" maxlength="80" placeholder="产品名称" />
        <el-input v-if="!current.productVersion" v-model="version" maxlength="80" placeholder="版本号" />
        <el-input v-model="detail" type="textarea" maxlength="800" placeholder="触发步骤、错误码或已尝试的操作（若无法提供可直接点击下方转人工）" />
        <div class="case-actions">
          <el-button type="primary" :disabled="busy || !detail.trim() || !(current.product || product.trim()) || !(current.productVersion || version.trim())"
            @click="update('clarify',{version:current.version,product:current.product||product,productVersion:current.productVersion||version,detail})">补充并重新诊断</el-button>
          <el-button type="warning" plain :disabled="busy"
            @click="update('clarify',{version:current.version,product:current.product||product||null,productVersion:current.productVersion||version||null,detail:detail.trim()||null,cannotSupplement:true})">无法提供信息，转人工排查</el-button>
        </div>
      </section>
      <section class="rag-box">
        <div class="sec-head">
          <h4>文档建议 · {{ rag[current.ragStatus] || current.ragStatus }}</h4>
          <div class="case-tags">
            <el-tag size="small" :type="info.decisionStatus==='DEGRADED' ? 'danger' : (info.decisionStatus==='CONFLICT' ? 'warning' : 'primary')" effect="plain">
              {{ decisionLabels[info.decisionStatus] || info.decisionStatus || rag[current.ragStatus] }}
            </el-tag>
            <el-tag size="small" type="primary" effect="plain">来源：知识库官方文档检索</el-tag>
          </div>
        </div>
        <el-alert v-if="current.ragStatus==='DEGRADED'" type="error" :closable="false" class="exp-notice"
          title="下游知识库检索服务暂时故障或熔断降级（与知识库无证据、证据冲突相互独立）。可稍后刷新重试或直接由工程师人工排查。" />
        <el-alert v-else-if="current.ragStatus==='CONFLICT' || info.conflictDetected" type="warning" :closable="false" class="exp-notice"
          title="检索到的官方文档存在相互矛盾的结论，系统已拒绝自动生成建议，请由工程师人工裁决。" />
        <el-alert v-else-if="info.decisionStatus==='MANUAL_ESCALATED'" type="info" :closable="false" class="exp-notice"
          title="用户反馈无法提供进一步补充信息，已停止自动追问并直接转由工程师人工排查。" />
        <el-alert v-else-if="current.ragStatus==='NO_EVIDENCE' && info.manual" type="info" :closable="false" class="exp-notice"
          title="当前文档检索证据不足以支撑可靠结论，系统已明确拒答并转人工排查。" />
        <p v-if="current.ragSuggestion">{{ current.ragSuggestion }}</p>
        <p v-if="info.manual">请交由工程师人工排查。</p>
        <el-button v-if="current.ragStatus==='READY'" :disabled="busy" @click="update('adopt-rag')">采纳文档建议</el-button>
      </section>
      <section v-if="current.product && current.productVersion" class="exp-box">
        <div class="sec-head">
          <h4>历史经验建议 · 同工作区同版本已验证经验</h4>
          <el-tag size="small" type="warning" effect="plain">来源：历史工单复用（非官方文档）</el-tag>
        </div>
        <el-alert type="info" :closable="false" class="exp-notice"
          title="适用性提示：仅展示同工作区、同产品与同版本且经工程师确认有效的经验；不可替代官方文档或标准指令，不会自动执行，请核对当前环境并注意脱敏。" />
        <p v-if="!info.cases.length" class="muted">暂无同工作区 {{ current.product }} {{ current.productVersion }} 高相关已验证历史经验。</p>
        <div v-for="c in info.cases" :key="c.ticketId" class="case-card">
          <div class="case-head">
            <strong>来源工单 {{ c.ticketNo }}<template v-if="c.title"> · {{ c.title }}</template></strong>
            <div class="case-tags">
              <el-tag size="small" effect="plain">{{ scoreSources[c.scoreSource] || c.scoreSource }}</el-tag>
              <el-tag size="small" type="info" effect="plain">相似度 {{ Number(c.similarity ?? c.score).toFixed(2) }}</el-tag>
            </div>
          </div>
          <small v-if="c.sourceNotice">{{ c.sourceNotice }}</small>
          <p v-if="c.rootCause"><strong>确认根因：</strong>{{ c.rootCause }}</p>
          <p><strong>脱敏步骤：</strong>{{ c.solution }}</p>
          <div class="case-actions">
            <el-button size="small" :type="c.myFeedback==='HELPFUL' ? 'success' : 'default'"
              :disabled="busy || c.myFeedback==='HELPFUL'" @click="rateCase(c, true)">
              复用有效 ({{ c.helpfulCount ?? 0 }})
            </el-button>
            <el-button size="small" :type="c.myFeedback==='UNHELPFUL' ? 'danger' : 'default'"
              :disabled="busy || c.myFeedback==='UNHELPFUL'" @click="rateCase(c, false)">
              复用无效 ({{ c.unhelpfulCount ?? 0 }})
            </el-button>
            <el-button v-if="current.status==='RESOLVED' && info.feedback!=='EFFECTIVE'" size="small" link
              :disabled="busy" @click="applyCaseDraft(c)">
              填入解决草稿（不自动提交）
            </el-button>
          </div>
        </div>
      </section>
      <section>
        <h4>处理效果与经验沉淀 · {{ results[info.feedback] || '待反馈' }}</h4>
        <p v-if="current.rootCause"><strong>已确认根因：</strong>{{ current.rootCause }}</p>
        <p v-if="current.solution"><strong>已确认脱敏步骤：</strong>{{ current.solution }}</p>
        <template v-if="current.status==='RESOLVED' && info.feedback!=='EFFECTIVE'">
          <el-input v-model="rootCause" maxlength="600" placeholder="填写实际根因（请脱敏，移除密钥、账号与内网地址）" />
          <el-input type="textarea" maxlength="600" v-model="solution" placeholder="填写已验证的脱敏解决步骤，移除密钥和个人信息" />
          <el-button type="primary" :disabled="busy || !solution.trim() || !current.product || !current.productVersion" @click="feedback('EFFECTIVE')">确认有效并沉淀经验</el-button>
        </template>
        <el-button v-if="!['RESOLVED','CLOSED'].includes(current.status) && info.feedback!=='TRIED'" :disabled="busy" @click="feedback('TRIED')">已尝试</el-button>
        <el-button v-if="info.feedback!=='INEFFECTIVE'" :disabled="busy" @click="feedback('INEFFECTIVE')">无效</el-button>
      </section>
    </article>
  </div>
  <el-dialog v-model="creating" title="提交故障" width="min(520px,94vw)" :close-on-click-modal="false">
    <el-alert v-if="error" type="warning" :title="error" />
    <el-input v-model="draft.title" maxlength="200" placeholder="故障标题" />
    <el-input v-model="draft.description" maxlength="3500" type="textarea" :rows="4" placeholder="描述现象，请勿提交敏感信息" />
    <el-input v-model="draft.product" maxlength="80" placeholder="产品名称（可后补）" />
    <el-input v-model="draft.productVersion" maxlength="80" placeholder="版本号（可后补）" />
    <template #footer><el-button type="primary" :loading="busy" :disabled="!draft.title?.trim() || !draft.description?.trim()" @click="submit">创建任务</el-button></template>
  </el-dialog>
</template>

<style scoped>
.desk{display:grid;grid-template-columns:minmax(230px,30%) minmax(0,1fr);gap:20px;margin-top:16px}
aside,article{background:white;border:1px solid var(--sd-border);border-radius:12px;padding:18px;overflow-wrap:anywhere}
aside{align-self:start;padding:10px}
aside button{display:block;text-align:left;padding:14px;width:100%;background:none;border:0;cursor:pointer;border-radius:8px;color:inherit}
aside button:hover,.chosen{background:#eff6ff;color:#1d4ed8}
small{display:block;color:#64748b;margin:6px 0}
section{border-top:1px solid var(--sd-border);margin-top:18px;padding-top:16px}
h3,h4{margin:6px 0 12px}p{white-space:pre-wrap;line-height:1.7;font-size:14px}
.sec-head,.case-head,.case-tags,.case-actions{display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;gap:8px}
.case-tags,.case-actions{justify-content:flex-start}
.exp-notice{margin-bottom:12px}
.case-card{background:#f8fafc;border:1px solid #e2e8f0;border-radius:10px;padding:12px 14px;margin-top:10px}
.muted{color:#64748b}
.el-input,.el-textarea{margin-bottom:12px}
@media(max-width:760px){.desk{grid-template-columns:1fr}}
</style>
