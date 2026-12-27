import {cleanupItems, differences, Edition, formatSize, Relation, skipLabel} from '@/services/content'

describe('作品档案', () => {
  it('only submits verified identities and rejects the whole selection if one is missing', () => {
    const row = {editionId: 'original', bookId: 'copy', hash: 'verified', title: 'Book'} as Edition
    expect(cleanupItems([row])).toEqual([{editionId: 'original', bookId: 'copy', hash: 'verified'}])
    expect(() => cleanupItems([row, {...row, hash: undefined}])).toThrow('缺少文件身份')
    expect(() => cleanupItems([{...row, bookId: undefined}])).toThrow('缺少文件身份')
  })

  it('displays the correct side when the incoming edition sorts last', () => {
    const row = {first: 'a', second: 'b', evidence: JSON.stringify({incoming: 'b', leftOnly: [3, 5], rightOnly: [2]})} as Relation
    expect(differences(row, true)).toEqual('差异页 2')
    expect(differences(row, false)).toEqual('差异页 3、5')
    expect(differences({...row, evidence: '{}'}, false)).toBe('')
  })

  it('distinguishes content skips and source history and uses binary sizes', () => {
    expect(skipLabel('CONTENT')).toBe('正文重复')
    expect(skipLabel('HISTORY')).toBe('来源历史')
    expect(formatSize(2 ** 31)).toBe('2.0 GiB')
  })
})
