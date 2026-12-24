import { describe, expect, it } from 'vitest'
import { fileSize, MAX_FILE_BYTES, refusal } from './files'

describe('refusal', () => {
  it('accepts the allowed types up to exactly the limit', () => {
    expect(refusal({ type: 'image/png', size: MAX_FILE_BYTES })).toBeNull()
    expect(refusal({ type: 'application/pdf', size: 1 })).toBeNull()
  })

  it('refuses other types, files over the limit and empty files', () => {
    expect(refusal({ type: 'image/svg+xml', size: 10 })).toMatch(/Only PNG/)
    expect(refusal({ type: '', size: 10 })).toMatch(/Only PNG/)
    expect(refusal({ type: 'image/png', size: MAX_FILE_BYTES + 1 })).toMatch(/5 MB/)
    expect(refusal({ type: 'image/png', size: 0 })).toMatch(/empty/)
  })
})

describe('fileSize', () => {
  it('uses a readable unit', () => {
    expect(fileSize(900)).toBe('900 B')
    expect(fileSize(2048)).toBe('2 KB')
    expect(fileSize(1024 * 1024 - 1)).toBe('1.0 MB')
    expect(fileSize(MAX_FILE_BYTES)).toBe('5.0 MB')
  })
})
