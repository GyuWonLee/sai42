import type { ButtonHTMLAttributes } from 'react'

// 11-09 공통 네모 버튼. 모양 · 크기 값은 button.css에 있다.
// - fill: 주 동작(저장 · 확인 · 올리기) / line: 나머지(취소 · 다시 처리 · 더 보기)
// - sm 30px: 목록 줄 안 / md 36px: 기본 / lg 48px: 로그인 · 가입의 큰 단추
// 같은 줄 · 같은 흐름에서는 크기를 섞지 않는다.
export type ButtonVariant = 'fill' | 'line'
export type ButtonSize = 'sm' | 'md' | 'lg'

// <Link> · <label> · <a>처럼 <button>이 아닌 곳에 버튼 모양을 입힐 때 쓴다.
export function buttonClass(variant: ButtonVariant = 'line', size: ButtonSize = 'md', className?: string) {
  return `ui-btn ui-btn-${variant} ui-btn-${size}${className ? ` ${className}` : ''}`
}

type ButtonProps = ButtonHTMLAttributes<HTMLButtonElement> & { variant?: ButtonVariant; size?: ButtonSize }

export function Button({ variant = 'line', size = 'md', type = 'button', className, ...props }: ButtonProps) {
  return <button type={type} className={buttonClass(variant, size, className)} {...props} />
}
