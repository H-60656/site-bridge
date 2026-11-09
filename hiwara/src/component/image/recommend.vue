<script setup lang="ts">
import { ref } from 'vue';
import { useI18n } from 'vue-i18n';
import cardButton from '../cardButton.vue';
import {
  getImageRecommendByUser as api_getImageRecommendByUser,
  getImageRecommendByOther as api_getImageRecommendByOther
} from '../../core/api';
import { showShortToast } from '../../core/toast';
import type { IwaraImageItem } from '../../types/iwara';

const { t } = useI18n();

// 调用方：src/views/image.vue:349 / :362 → `:pid` `:uid` 都是 ref<string>，
// `:isAI` 是 ref<boolean>（route.query.isAI === 'true'）
const props = defineProps<{
  pid: string;
  uid: string;
  isAI: boolean;
}>();

interface ListItem {
  id: string;
  title: string;
  img: string;
  author: string;
  time: string;
  viewNum: number;
  likeNum: number;
  longNum: number;
  isR18: boolean;
}
const authorOtherVideoList = ref<ListItem[]>([]);
const recommendVideoList = ref<ListItem[]>([]);

getImageRecommendByUser()
getImageRecommendByOther()
async function getImageRecommendByUser() {
  try {
    const res = await api_getImageRecommendByUser(props.pid, props.uid, props.isAI);
    if (!res.ok)
      throw new Error(`状态码：${res.status}, 错误信息：${res.data?.message ?? 'unknown'}`);
    if (res.data.results && res.data.results.length > 0) {
      const newImages = res.data.results.map((item: IwaraImageItem) => {
        return {
          id: item.id || '',
          title: item.title || '',
          img: item.thumbnail ? `https://i.iwara.tv/image/thumbnail/${item.thumbnail.id}/${item.thumbnail.id}.jpg` : 'file-loss',
          author: item.user?.name || item.user?.username || 'Unknown',
          time: item.createdAt || '',
          viewNum: item.numViews || 0,
          likeNum: item.numLikes || 0,
          longNum: item.numImages || 0,
          isR18: item.rating === 'ecchi' || item.rating === 'r18'
        };
      });
      authorOtherVideoList.value = newImages;
    }
  } catch (error) {
    console.error('该用户其他插画推荐获取失败：', error);
    showShortToast(t('common.fetchRecommendFailed'));
    throw error;
  }
}
async function getImageRecommendByOther() {
  try {
    const res = await api_getImageRecommendByOther(props.pid, props.isAI);
    if (!res.ok)
      throw new Error(`状态码：${res.status}, 错误信息：${res.data?.message ?? 'unknown'}`);
    if (res.data.results && res.data.results.length > 0) {
      const newImages = res.data.results.map((item: IwaraImageItem) => {
        return {
          id: item.id || '',
          title: item.title || '',
          img: item.thumbnail ? `https://i.iwara.tv/image/thumbnail/${item.thumbnail.id}/${item.thumbnail.id}.jpg` : 'file-loss',
          author: item.user?.name || item.user?.username || 'Unknown',
          time: item.createdAt || '',
          viewNum: item.numViews || 0,
          likeNum: item.numLikes || 0,
          longNum: item.numImages || 0,
          isR18: item.rating === 'ecchi' || item.rating === 'r18'
        };
      });
      recommendVideoList.value = newImages;
    }
  } catch (error) {
    console.error('更多插画推荐获取失败：', error);
    showShortToast(t('common.fetchRecommendFailed'));
    throw error;
  }
}
</script>

<template>
  <div class="recommend">
    <div v-if="authorOtherVideoList.length > 0">
      <div class="label">
        {{ t('imageView.authorOtherImages') }}
      </div>
      <div class="lists">
        <cardButton v-for="item in authorOtherVideoList" :key="item.id" type="image" :isAI="props.isAI" :data="{
          id: item.id || '',
          title: item.title || '',
          img: item.img,
          author: item.author,
          time: item.time,
          viewNum: item.viewNum,
          likeNum: item.likeNum,
          longNum: item.longNum,
          isR18: item.isR18
        }" />
      </div>
    </div>
    <div v-if="recommendVideoList.length > 0">
      <div class="label">
        {{ t('player.moreRecommend') }}
      </div>
      <div class="lists">
        <cardButton v-for="item in recommendVideoList" :key="item.id" type="image" :isAI="props.isAI" :data="{
          id: item.id || '',
          title: item.title || '',
          img: item.img,
          author: item.author,
          time: item.time,
          viewNum: item.viewNum,
          likeNum: item.likeNum,
          longNum: item.longNum,
          isR18: item.isR18
        }" />
      </div>
    </div>
  </div>
</template>

<style lang="scss" scoped>
.recommend {
  padding: 0 10px 10px 10px;

  .label {
    font-size: 1rem;
    margin: 10px 0;
  }

  .lists {
    display: grid;
    grid-template-columns: repeat(2, 1fr);
    gap: 10px;
    // padding: 10px;
  }
}
</style>