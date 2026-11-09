<script setup lang="ts">
import type { InfiniteScrollLoadState } from '../../types/infiniteScroll';
import { onActivated, ref, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import { ai } from '../../core/store';
import { search } from '../../core/api/video';
import loadingHuawu from '../loadingHuawu.vue';
import errorHuawu from '../errorHuawu.vue';
import { showShortToast } from '../../core/toast';
import type { IwaraSearchUser } from '../../types/iwara';
import userListItem from '../friends/userListItem.vue';
import type { VInfiniteScroll } from 'vuetify/components'

const aiStore = ai();
const { t } = useI18n();

const props = defineProps<{
  keyword: string;
}>();

interface UserItem {
  uid: string;
  username: string;
  nickname: string;
  avatar: string;
}

const userResult = ref<UserItem[]>([]);
const userPage = ref(0);
const userLoadMoreFailed = ref(false);
const userIsLoading = ref(false);
const userHasFinished = ref(false);

type ListState = 'failed' | 'empty' | 'loading' | 'success';
const userState = ref<ListState>('loading');

const listView = ref<InstanceType<typeof VInfiniteScroll>>();
let scrollTop = 0;

// 加载更多用户数据
const loadMoreUserData = async ({ done }: InfiniteScrollLoadState = { done: () => { } }) => {
  if (userIsLoading.value || userHasFinished.value) return;
  userIsLoading.value = true;

  try {
    const res = await search(props.keyword, userPage.value, 'users', aiStore.value);
    if (!res.ok) throw new Error(`状态码：${res.status}, 错误信息：${res.data?.message ?? 'unknown'}`);

    if (res.data.results && res.data.results.length > 0) {
      if (userPage.value === 0 && userState.value === 'loading') userState.value = 'success';

      const newUsers = res.data.results.map((item: IwaraSearchUser) => {
        // 构造头像URL，与 following.vue 的模式一致。
        // 搜索接口的 avatar 有两种形状：资源对象 {id,name}，或直接是 id 字符串，
        // 所以先判定类型再取值（原实现靠 `||` 兜底，遇到对象时拼出 "[object Object]"）。
        const avatarRef = item.avatar;
        let avatarUrl = 'no-avatar';
        if (typeof avatarRef === 'string' && avatarRef) {
          avatarUrl = `https://i.iwara.tv/image/avatar/${avatarRef}/thumbnail-0.jpg`;
        } else if (avatarRef && typeof avatarRef === 'object' && avatarRef.id) {
          avatarUrl = `https://i.iwara.tv/image/avatar/${avatarRef.id}/${avatarRef.name || 'thumbnail-0.jpg'}`;
        }

        return {
          uid: item.id || '',
          username: item.username || '',
          nickname: item.name || '',
          avatar: avatarUrl
        };
      });

      userResult.value = [...userResult.value, ...newUsers];
      userPage.value++;
      userLoadMoreFailed.value = false;
      done('ok');
    } else {
      userHasFinished.value = true;
      if (userPage.value === 0 && userState.value === 'loading') userState.value = 'empty';
      done('empty');
    }
  } catch (error) {
    console.error('加载用户搜索结果失败:', error);
    showShortToast(t('search.loadingUserFailed'));
    if (userPage.value === 0 && userState.value === 'loading') {
      userState.value = 'failed';
    } else {
      userLoadMoreFailed.value = true;
    }
    done('error');
  } finally {
    userIsLoading.value = false;
  }
};

// 执行搜索（当 keyword 变化时）
const startSearch = () => {
  if (props.keyword && userState.value === 'loading') {
    userResult.value = [];
    userPage.value = 0;
    userHasFinished.value = false;
    userLoadMoreFailed.value = false;
    loadMoreUserData();
  }
};

// 监听 keyword 变化，重新搜索
watch(() => props.keyword, (newKeyword) => {
  if (newKeyword && userState.value !== 'loading') {
    userResult.value = [];
    userPage.value = 0;
    userHasFinished.value = false;
    userLoadMoreFailed.value = false;
    userState.value = 'loading';
    loadMoreUserData();
  }
});

defineExpose({
  startSearch
});

// 点击错误图片刷新数据
const handleErrorClick = () => {
  userResult.value = [];
  userPage.value = 0;
  userHasFinished.value = false;
  userLoadMoreFailed.value = false;
  userState.value = 'loading';
  loadMoreUserData();
};

// 滚动监听
function handleScroll(e: Event): void {
  scrollTop = (e.target as HTMLElement).scrollTop;
}
// 回到此页面时恢复滚动位置
onActivated(() => {
  if (listView.value)
    listView.value.$el.scrollTop = scrollTop;
});
</script>

<template>
  <div v-if="userState === 'loading'" class="loading">
    <loadingHuawu>{{ t('common.loading') }}</loadingHuawu>
  </div>
  <div v-else-if="userState === 'failed'" class="loading" @click="handleErrorClick">
    <errorHuawu>{{ t('search.userFailedTip') }}</errorHuawu>
  </div>
  <div v-else-if="userState === 'empty'" class="loading" @click="handleErrorClick">
    <errorHuawu>{{ t('search.userEmpty') }}</errorHuawu>
  </div>
  <v-infinite-scroll v-else color="#00796B" @load="loadMoreUserData" :disabled="userHasFinished" class="list-view"
    ref="listView" @scroll="handleScroll">
    <div class="list-container">
      <user-list-item v-for="(item, index) in userResult" :key="index" :item="{
        uid: item.uid,
        username: item.username,
        nickname: item.nickname,
        avatar: item.avatar,
        signature: '',
        videoNum: 0,
        imageNum: 0,
        followNum: 0,
        fansNum: 0,
        friendNum: 0,
        following: false,
        fansing: false,
        friending: false
      }" />
    </div>
    <template v-slot:error="{ props }">
      <div class="load-more-failed">
        <span>{{ t('common.loadFailedSuffix') }}</span>
        <span class="retry-btn" v-bind=props>{{ t('common.retry') }}</span>
      </div>
    </template>
    <template v-slot:empty>
      <div class="listEnd">{{ t('common.reachedBottomCat') }}</div>
    </template>
  </v-infinite-scroll>
</template>

<style lang="scss" scoped>
.list-view {
  $top: calc(env(safe-area-inset-top, 0) + 60px + 36px);
  $bottom: calc(env(safe-area-inset-bottom, 0));
  height: calc(100vh - $top - 10px - $bottom);
  padding-top: calc($top + 10px);
  padding-bottom: $bottom;
  overflow: auto;

  &::-webkit-scrollbar-track {
    margin: calc($top + 4px) 0 calc($bottom + 4px) 0;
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
  color: #757575;
  padding: 4px 0;
}

.load-more-failed {
  text-align: center;
  padding: 10px 0;
  color: #757575;
  font-size: 0.9rem;

  .retry-btn {
    color: #00796B;
    cursor: pointer;

    &:hover {
      opacity: 0.8;
      text-decoration: underline;
    }
  }
}
</style>
