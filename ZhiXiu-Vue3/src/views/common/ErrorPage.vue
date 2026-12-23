<script setup>
import { useUserStore } from '@/stores/user'

defineProps({
  code: { type: String, required: true },
  description: { type: String, required: true }
})

const userStore = useUserStore()
</script>

<template>
  <main class="error-page">
    <el-result
      :icon="code === '403' ? 'warning' : 'info'"
      :title="`${code} · ${$route.meta.title}`"
      :sub-title="description"
    >
      <template #extra>
        <el-button type="primary" @click="$router.replace(userStore.homePath)">
          {{ userStore.isLoggedIn ? '返回首页' : '前往登录' }}
        </el-button>
      </template>
    </el-result>
  </main>
</template>

<style scoped>
.error-page {
  display: grid;
  min-height: 100dvh;
  place-items: center;
}
</style>
