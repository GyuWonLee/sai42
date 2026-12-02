

// 네모 버튼은 공통 Button · buttonClass(./Button.tsx)를 쓴다(11-09). 여기에는 밑줄 글자 버튼만 남긴다.
export const btn = {
  text: 'font-semibold text-indigo underline-offset-4 hover:underline',
}

export const input = 'form-input brand-input min-w-0 w-full border border-line bg-white px-4 text-[16px] text-ink outline-none transition placeholder:text-faint focus:border-indigo focus:ring-4 focus:ring-indigo/10'

// 랜딩(소개) 페이지 전용. 앱 안 버튼과 따로 둔다(11-09 공통 버튼에서 뺌)
export const landingBtn = {
  dark: 'brand-button brand-button-primary inline-flex items-center justify-center gap-2 px-6 text-[16px] font-semibold transition-colors disabled:opacity-40',
  white: 'brand-button brand-button-inverse inline-flex items-center justify-center gap-2 px-6 text-[16px] font-semibold transition-colors disabled:opacity-40',
  line: 'brand-button brand-button-outline inline-flex items-center justify-center gap-2 px-5 text-[16px] font-semibold transition-colors',
}
