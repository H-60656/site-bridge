<script setup lang="ts">
import type { InfiniteScrollLoadState } from '../../types/infiniteScroll';
import { ref, computed, onActivated, onDeactivated } from 'vue';
import { useI18n } from 'vue-i18n';
import { getVideoHistoryList, getVideoHistoryProgress } from '../../core/database';
import { showShortToast } from '../../core/toast';
import MediaItem from '../MediaItem.vue';
import loadingHuawu from '../loadingHuawu.vue';
import errorHuawu from '../errorHuawu.vue';

// 定义列表项接口
interface ListItem {
  id: string;
  title: string;
  img: string;
  author: string;
  createTime: string;
  longNum: number;
  isR18: boolean;
  dateText: string;
  timestamp?: number;
  // 断点续播：已看位置 / 总时长（秒），老记录都是 0
  position?: number;
  duration?: number;
  // 已看百分比（0-100 的整数）；0 表示没有进度，不显示任何进度元素
  progressPercent?: number;
}

const { t } = useI18n();

const videoHistory = ref<ListItem[]>([]);
const videoPage = ref(0); // 改为从0开始，与subscribe.vue保持一致
const pageSize = 15;
const videoIsLoading = ref(false);
const videoHasFinished = ref(false);

// 加载更多失败标记
const videoLoadMoreFailed = ref(false);

// 断点续播：由 position / duration 算出已看百分比（整数 0-100）
// 老记录（迁移前写入的行）position / duration 都是 NULL → 兜底 0 → 不显示进度
const getProgressPercent = (position?: number, duration?: number): number => {
  const safePosition = Number(position) || 0;
  const safeDuration = Number(duration) || 0;
  if (safePosition <= 0 || safeDuration <= 0) {
    return 0;
  }
  const percent = Math.round((safePosition / safeDuration) * 100);
  if (!Number.isFinite(percent)) {
    return 0;
  }
  return Math.min(100, Math.max(0, percent));
};

// 聚合状态：'failed' | 'empty' | 'loading' | 'success'
type ListState = 'failed' | 'empty' | 'loading' | 'success';
const videoState = ref<ListState>('loading');

// 加载更多视频数据
const loadMoreVideoData = async ({ done }: InfiniteScrollLoadState = { done: () => { } }) => {
  if (videoIsLoading.value || videoHasFinished.value) {
    return;
  }

  videoIsLoading.value = true;

  try {
    // console.log('加载视频历史，页码:', videoPage.value);
    const newItems = await getVideoHistoryList(videoPage.value, pageSize);

    if (newItems.length > 0) {
      // 如果是第一页且之前是 loading 状态，更新为 success
      if (videoPage.value === 0 && videoState.value === 'loading') {
        videoState.value = 'success';
      }

      // 转换数据格式
      const convertedItems = newItems.map(item => ({
        ...item,
        longNum: Number(item.longNum), // 将 string 转换为 number
        dateText: item.lastWatchDate,
        timestamp: item.accessTime,
        // 断点续播进度：老记录 / 没看过的记录 position=0，这里算出来是 0 → 不显示
        progressPercent: getProgressPercent(item.position, item.duration)
      }));

      // 追加数据
      videoHistory.value = [...videoHistory.value, ...convertedItems];
      videoPage.value++;

      // console.log('视频历史加载成功，新增', newItems.length, '条');
      done('ok');
    } else {
      videoHasFinished.value = true;

      // 如果还没开始加载（第一页）且没有数据，更新为 empty
      if (videoPage.value === 0 && videoState.value === 'loading') {
        videoState.value = 'empty';
      }

      // console.log('视频历史已全部加载');
      done('empty');
    }
  } catch (error) {
    console.error('加载视频历史失败:', error);
    showShortToast(t('common.error'));

    // 如果是第一页加载失败，更新为 failed
    if (videoPage.value === 0 && videoState.value === 'loading') {
      videoState.value = 'failed';
    } else {
      // 翻页加载失败，设置失败标记
      videoLoadMoreFailed.value = true;
    }
    done('error');
  } finally {
    videoIsLoading.value = false;
  }
};

// 内部加载函数（用于初始化和刷新，不需要 done 回调）
const loadVideoDataInternal = async () => {
  await loadMoreVideoData();
};

// 刷新数据
const refreshData = () => {
  // console.log('刷新视频历史数据');
  // 清空视频列表数据
  videoHistory.value = [];
  videoPage.value = 0;
  videoHasFinished.value = false;
  videoLoadMoreFailed.value = false;
  videoState.value = 'loading';

  // 重新加载第一页
  loadVideoDataInternal();
};

// 点击错误图片刷新数据
const handleErrorClick = () => {
  refreshData();
};

// 按日期分组数据（使用 computed 缓存结果，避免每次渲染都重新计算）
const groupedVideoHistory = computed(() => {
  const grouped: Record<string, ListItem[]> = {};

  // 创建副本进行排序，避免修改原数组
  const sortedItems = [...videoHistory.value].sort((a, b) =>
    new Date(b.dateText).getTime() - new Date(a.dateText).getTime()
  );

  // 按日期分组
  sortedItems.forEach(item => {
    if (!grouped[item.dateText]) {
      grouped[item.dateText] = [];
    }
    grouped[item.dateText].push(item);
  });

  return grouped;
});

// 初始加载第一页数据
loadMoreVideoData();

const videoListView = ref();
let videoScrollTop = 0;

// 处理滚动事件
function handleVideoScroll(event: Event): void {
  const target = event.target as HTMLElement;
  if (target) {
    videoScrollTop = target.scrollTop;
  }
}

// 从播放页返回时（tab 被 keep-alive 缓存着，列表不会重新拉取），
// 已渲染条目的进度百分比还是进播放页之前的旧值。这里只就地刷新进度字段，
// 不动分页状态和滚动位置，避免整页重载把用户滚到的位置丢掉。
const syncProgressInPlace = async () => {
  if (videoHistory.value.length === 0) return;
  // 记下快照长度：等待期间如果刚好翻页追加了新数据，就放弃这次回写，
  // 免得把新加载的一页覆盖掉
  const snapshot = videoHistory.value.slice();
  try {
    const updated = await Promise.all(
      snapshot.map(async (item) => {
        if (!item.id) return item;
        const progress = await getVideoHistoryProgress(item.id);
        return {
          ...item,
          position: progress.position,
          duration: progress.duration,
          progressPercent: getProgressPercent(progress.position, progress.duration)
        };
      })
    );
    if (videoHistory.value.length !== snapshot.length) return;
    videoHistory.value = updated;
  } catch (error) {
    // 刷新进度失败不影响列表展示，保持旧值即可
    console.warn('刷新视频历史进度失败:', error);
  }
};

// 页面激活时恢复滚动位置
onActivated(() => {
  if (videoListView.value && videoListView.value.$el) {
    videoListView.value.$el.scrollTop = videoScrollTop;
  }
  syncProgressInPlace();
});

// 页面停用时保存滚动位置（已在handleVideoScroll中实时保存）
onDeactivated(() => {
  // 滚动位置已在滚动事件中实时保存，这里可以执行其他清理操作
});

// 暴露刷新方法供父组件调用
defineExpose({
  refreshData
});
</script>

<template>
  <!-- 加载状态 -->
  <div v-if="videoState === 'loading'" class="loading">
    <loadingHuawu>{{ t('history.video.loading') }}</loadingHuawu>
    <!-- 数据加载中 -->
  </div>

  <!-- 加载失败状态 -->
  <div v-else-if="videoState === 'failed'" class="loading" @click="handleErrorClick">
    <errorHuawu>{{ t('history.video.error') }}</errorHuawu>
    <!-- 视频历史加载失败了喵~ -->
  </div>

  <!-- 空数据状态 -->
  <div v-else-if="videoState === 'empty'" class="loading" @click="handleErrorClick">
    <errorHuawu>{{ t('history.video.noRecords') }}</errorHuawu>
    <!-- 暂无视频历史记录 -->
  </div>

  <!-- 成功加载状态 -->
  <v-infinite-scroll v-else ref="videoListView" color="#00796B" @load="loadMoreVideoData" :disabled="videoHasFinished"
    @scroll="handleVideoScroll" class="list-view">
    <div v-for="(groupItems, date) in groupedVideoHistory" :key="date" class="date-group">
      <div class="date-header">{{ date === new Date().toISOString().split('T')[0] ? t('history.video.today') : date }}</div>
      <!-- {{ date === new Date().toISOString().split('T')[0] ? '今天' : date }} -->
      <v-list lines="two" class="pa-0">
        <div v-for="(item, index) in groupItems" :key="index" class="history-row">
          <MediaItem :item="item" type="video" />
          <!--
            断点续播进度：只用纯数字 + % 表达，不引入任何文案（locale 文件不在本次改动范围）。
            没有进度（progressPercent 为 0）时整块不渲染，老记录排版保持原样。
          -->
          <template v-if="item.progressPercent && item.progressPercent > 0">
            <div class="progress-chip" :title="`${item.progressPercent}%`">{{ item.progressPercent }}%</div>
            <div class="progress-track">
              <div class="progress-fill" :style="{ width: `${item.progressPercent}%` }"></div>
            </div>
          </template>
        </div>
      </v-list>
    </div>
  </v-infinite-scroll>
</template>

<style lang="scss" scoped>
.list-view {
  $top: calc(env(safe-area-inset-top, 0) + 60px + 40px);
  $bottom: calc(env(safe-area-inset-bottom, 0));
  height: 100vh;
  padding-top: $top;
  padding-bottom: $bottom;
  overflow: auto;

  // 隐藏 Vuetify 内建的 "No more" 提示
  :deep(.v-infinite-scroll__side) {
    display: none;
  }

  &::-webkit-scrollbar-track {
    margin: calc($top + 4px) 0 calc($bottom + 4px) 0;
  }

  .date-group {
    .date-header {
      padding: 12px 16px 8px;
      background-color: var(--color-bg-section-alt);
      font-size: 0.8rem;
      color: var(--color-text-placeholder);
      font-weight: 500;
    }
  }

  // 断点续播进度：行容器负责定位，MediaItem 内部排版不受影响
  .history-row {
    position: relative;

    // 给右下角的百分比角标留出空间，避免和已有的时间文案重叠
    :deep(.list-stats) {
      padding-right: 56px;
    }

    // 百分比角标：贴在条目右下角，纯数字 + %，无任何文案
    .progress-chip {
      position: absolute;
      right: 12px;
      bottom: 10px;
      padding: 1px 6px;
      border-radius: 8px;
      background-color: var(--color-primary);
      color: var(--color-text-on-image);
      font-size: 0.7rem;
      line-height: 1.4;
      pointer-events: none;
    }

    // 已看进度条：整行底部 3px，宽度即百分比
    .progress-track {
      position: absolute;
      left: 0;
      right: 0;
      bottom: 0;
      height: 3px;
      background-color: var(--color-border-light);
      pointer-events: none;

      .progress-fill {
        height: 100%;
        background-color: var(--color-primary);
        transition: width 0.2s ease;
      }
    }
  }
}

.loading {
  height: 100vh;
  display: flex;
  flex-direction: column;
  justify-content: center;
  align-items: center;
}

.listEnd {
  color: var(--color-text-muted-light);
  padding: 4px 0;
}

.load-more-failed {
  text-align: center;
  padding: 10px 0;
  color: var(--color-text-muted-light);
  font-size: 0.9rem;

  .retry-btn {
    color: var(--color-retry-btn);
    cursor: pointer;

    &:hover {
      opacity: 0.8;
      text-decoration: underline;
    }
  }
}
</style>